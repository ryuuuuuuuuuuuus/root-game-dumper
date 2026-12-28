#!/usr/bin/env python3
"""End-to-end check of Dumper.java against a real process. Needs Linux, root, gcc, a JDK and binutils."""
import os
import shutil
import struct
import subprocess
import tempfile
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, "..", "src", "Dumper.java")
W = tempfile.mkdtemp(prefix="dumpertest-")
LIBS, CLASSES, OUT = (os.path.join(W, d) for d in ("libs", "classes", "out"))
os.makedirs(LIBS)
os.makedirs(OUT)
# What Android says about the installed game: a fake "dumpsys" and an install folder with a split APK.
INSTALLED = os.path.join(W, "installed")
os.makedirs(INSTALLED)
for name, entry, data in (("base.apk", "assets/bin/Data/Managed/Metadata/global-metadata.dat",
                           struct.pack("<II", 0xFAB11BAF, 31)),
                          ("split_config.arm64_v8a.apk", "lib/arm64-v8a/libil2cpp.so", b"x")):
    with zipfile.ZipFile(os.path.join(INSTALLED, name), "w") as z:
        z.writestr(entry, data)
DUMPSYS = os.path.join(W, "dumpsys")
with open(DUMPSYS, "w") as f:
    f.write("#!/bin/sh\necho '    codePath=%s'\necho '    versionCode=216 minSdk=24'\n"
            "echo '    versionName=2.0.16'\n" % INSTALLED)
os.chmod(DUMPSYS, 0o755)
ABOUT = ("version: 2.0.16 (code 216)", "abi: arm64-v8a", "unity metadata: 31",
         "split APK: yes (base.apk, split_config.arm64_v8a.apk)")


def sections(lines):
    """[heading] to the offset lines under it."""
    out, head = {}, None
    for line in lines:
        if line.startswith("["):
            head = line
        elif line.startswith("0x"):
            out.setdefault(head, []).append(line)
    return out



def sh(*args):
    return subprocess.run(args, check=True, capture_output=True, text=True).stdout


def dumper(*args, ok=True):
    r = subprocess.run(["java", "-cp", CLASSES, "Dumper", *args], capture_output=True, text=True,
                       env=dict(os.environ, DUMPER_DUMPSYS=DUMPSYS))
    assert (r.returncode == 0) == ok, (args, r.stdout, r.stderr)
    return r.stdout


def rows(text):
    return [line.split("\t")[1:] for line in text.splitlines() if line.startswith("@d\t")]


def saved_dir(text):
    return next(line[len("Saved to "):] for line in text.splitlines() if line.startswith("Saved to "))


def loads(path):
    with open(path, "rb") as f:
        data = f.read()
    phoff = struct.unpack_from("<Q", data, 32)[0]
    num = struct.unpack_from("<H", data, 56)[0]
    heads = [struct.unpack_from("<IIQQQQQQ", data, phoff + i * 56) for i in range(num)]
    return [(h[3], h[6]) for h in heads if h[0] == 1]   # (vaddr, memsz)


def symbols(path):
    return {p[2]: int(p[0], 16) for p in (l.split() for l in sh("nm", "-D", "--defined-only", path).splitlines()) if len(p) == 3}


def metadata(version):
    """global-metadata.dat for the classes in fake_il2cpp.c. v38+ has counted sections and 2-byte indices."""
    narrow = version >= 38
    ix = "H" if narrow else "i"
    strings = bytearray(b"\0")

    def s(name):
        at = len(strings)
        strings.extend(name.encode() + b"\0")
        return at

    # name, namespace, value type, nested classes, methods (name, rid), fields (name, type)
    classes = [("PlayerController", "Game", 0, [2], [("TakeDamage", 1), ("Abstract", 2), ("<Fire>b__0", 4)],
                [("health", 3), ("speed", 3), ("instance", 1), ("MaxHealth", 2), ("recoil", 3), ("coinReward", 4),
                 ("reloadSnd", 7), ("currentWeapon", 5), ("<Ammo>k__BackingField", 4)]),
               ("Vec", "Game", 1, [], [],
                [("x", 0), ("y", 0), ("m_CurrentHP", 0), ("shipName", 0), ("playerDamage", 6)]),
               ("Settings", "", 0, [], [("Update", 3)], []),
               ("ShopWeapon", "", 0, [], [], [("damage", 0)]),
               ("Helper", "", 0, [], [("GetDamage", 1)], [])]
    images = [("Assembly-CSharp.dll", 0, 4), ("UnityEngine.CoreModule.dll", 4, 1)]   # name, first class, classes
    types, methods, fields, nested = [], [], [], []
    for name, space, value, inner, own_methods, own_fields in classes:
        types.append(struct.pack("<II", s(name), s(space)) + bytes(8 if narrow else 20)
                     + struct.pack("<I8i8HII", 0, len(fields), len(methods), 0, 0, len(nested), 0, 0, 0,
                                   len(own_methods), 0, len(own_fields), 0, len(inner), 0, 0, 0, value, 0))
        nested += [struct.pack("<i", n) for n in inner]
        methods += [struct.pack("<I" + ix + ix + "Ii" + ix + "I4H", s(n), 0, 0, 0, 0, 0, 0x06000000 | rid, 0, 0, 0, 0)
                    for n, rid in own_methods]
        fields += [struct.pack("<I" + ix + "I", s(n), kind, 0) for n, kind in own_fields]
    image_records = [struct.pack("<Ii" + ix + "I" + ix + "IiIiI", s(n), 0, first, count, 0, 0, -1, 0, 0, 0)
                     for n, first, count in images]
    tables = {2: (bytes(strings), len(strings))}
    for i, records in ((5, methods), (11, fields), (15, nested), (19, types), (20, image_records)):
        tables[i] = (b"".join(records), len(records))
    header = 8 + 31 * (12 if narrow else 8)
    head, body = struct.pack("<II", 0xFAB11BAF, version), b""
    for i in range(31):
        data, count = tables.get(i, (b"", 0))
        head += struct.pack("<II", header + len(body), len(data)) + (struct.pack("<I", count) if narrow else b"")
        body += data
    return head + body


sh("javac", "-Xlint:all", "-Werror", "-d", CLASSES, "-sourcepath", os.path.dirname(SRC), SRC)
for name, soname, extra in (("libil2cpp.so", "libil2cpp.so", ["fake_il2cpp.c"]),
                            ("hidden.bin", "libUnreal.so", []), ("evil.bin", "../../../evil.so", [])):
    sh("gcc", "-shared", "-fPIC", "-Wl,-soname," + soname, "-o", os.path.join(LIBS, name),
       *(os.path.join(HERE, c) for c in ["fake_lib.c"] + extra))
sh("gcc", "-O1", "-Wall", "-o", os.path.join(W, "game"), os.path.join(HERE, "game.c"), "-ldl")

game = subprocess.Popen(["com.test.game", LIBS], executable=os.path.join(W, "game"), stdout=subprocess.PIPE, text=True)
try:
    meta31, meta39 = (int(x, 16) for x in game.stdout.readline().split())
    mem = os.open(f"/proc/{game.pid}/mem", os.O_RDONLY)

    listed = rows(dumper("list", "com.test.game"))
    assert listed == [["com.test.game", str(game.pid), "Unity IL2CPP"]], listed

    mods = {name: (int(base, 16), int(size)) for name, base, size in rows(dumper("modules", "com.test.game"))}
    assert {"libil2cpp.so", "libUnreal.so"} <= mods.keys(), mods
    assert any(n.endswith("evil.so") and "/" not in n and not n.startswith(".") for n in mods), mods
    assert not any("libc" in n for n in mods), mods

    apk = os.path.join(W, "base.apk")
    apk_meta = struct.pack("<II", 0xFAB11BAF, 31) + bytes(100)
    with zipfile.ZipFile(apk, "w") as z:
        z.writestr("assets/bin/Data/Managed/Metadata/global-metadata.dat", apk_meta)

    out = saved_dir(dumper("auto", "com.test.game", OUT, apk))
    base = mods["libil2cpp.so"][0]
    original = os.path.join(LIBS, "libil2cpp.so")
    raw = open(os.path.join(out, "libil2cpp.dump.so"), "rb").read()
    fixed_path = os.path.join(out, "libil2cpp.fixed.so")
    fixed = open(fixed_path, "rb").read()
    assert len(raw) == len(fixed) == mods["libil2cpp.so"][1]
    for vaddr, memsz in loads(original):
        assert raw[vaddr:vaddr + memsz] == os.pread(mem, memsz, base + vaddr), "raw differs at %x" % vaddr

    sym = symbols(original)
    q = lambda data, at: struct.unpack_from("<Q", data, at)[0]
    assert q(raw, sym["g_ptr"]) == base + sym["il2cpp_init"]
    assert q(fixed, sym["g_ptr"]) == sym["il2cpp_init"]
    assert q(fixed, sym["g_table"]) == sym["il2cpp_init"] and q(fixed, sym["g_table"] + 8) == sym["g_ptr"]
    assert "Number of section headers:         0" in sh("readelf", "-hW", fixed_path)
    assert "il2cpp_init" in sh("readelf", "-W", "--use-dynamic", "-s", fixed_path)

    for addr, size in ((meta31, 256 + 5000), (meta39, 380 + 9000)):
        with open(os.path.join(out, "global-metadata_%x.dat" % addr), "rb") as f:
            assert f.read() == os.pread(mem, size, addr)
    assert open(os.path.join(out, "global-metadata_apk.dat"), "rb").read() == apk_meta
    assert "dump address %x" % base in open(os.path.join(out, "info.txt")).read()
    assert "com.test.game" not in os.listdir(W) and not os.path.exists(os.path.join(W, "evil.dump.so"))

    # Unencrypted metadata in the APK spares the game the memory search.
    good_apk = os.path.join(W, "good.apk")
    header = b"".join(struct.pack("<II", 256 if p == 8 else 356, 100 if p == 8 else 0) for p in range(8, 256, 8))
    with zipfile.ZipFile(good_apk, "w") as z:
        z.writestr("assets/bin/Data/Managed/Metadata/global-metadata.dat",
                   struct.pack("<II", 0xFAB11BAF, 31) + header + bytes(100))
    text = dumper("auto", "com.test.game", OUT, good_apk)
    assert "Skipped the memory search" in text and "Found metadata" not in text, text
    assert [n for n in os.listdir(saved_dir(text)) if n.startswith("global-metadata")] == ["global-metadata_apk.dat"]

    one = saved_dir(dumper("lib", "com.test.game", OUT, "%x" % mods["libUnreal.so"][0]))
    about = open(os.path.join(one, "info.txt")).read().split("\n")
    assert all(a in about for a in ABOUT), about
    assert sorted(os.listdir(one)) == ["info.txt", "libUnreal.dump.so", "libUnreal.fixed.so"], os.listdir(one)

    want = int(rows(dumper("memsize", "com.test.game"))[0][0])
    mdir = saved_dir(dumper("mem", "com.test.game", OUT))
    got = sum(os.path.getsize(os.path.join(mdir, "memory", f)) for f in os.listdir(os.path.join(mdir, "memory")))
    assert 0 < got <= want, (got, want)

    apkdir = saved_dir(dumper("apk", "com.test.game", OUT, apk))
    assert open(os.path.join(apkdir, "base.apk"), "rb").read() == open(apk, "rb").read()

    # Offsets only: one text file, with method offsets from the library and field offsets inside the object.
    for version in (31, 39):
        unity_apk = os.path.join(W, "v%d.apk" % version)
        with zipfile.ZipFile(unity_apk, "w") as z:
            z.writestr("assets/bin/Data/Managed/Metadata/global-metadata.dat", metadata(version))
        odir = saved_dir(dumper("offsets", "com.test.game", OUT, unity_apk))
        assert os.listdir(odir) == ["offsets.txt"], os.listdir(odir)
        lines = open(os.path.join(odir, "offsets.txt")).read().split("\n")
        assert all("// " + a in lines for a in ABOUT), lines
        parts = sections(lines)
        own, rest = (parts["[libil2cpp.so exports: %s]" % k] for k in ("game", "libraries and plain C names"))
        assert {l.split()[1] for l in own} >= {"g_game", "g_coins", "_Z10GameUpdatev"}, own
        assert {l.split()[1] for l in rest} >= {"il2cpp_init", "ma_clip_samples", "_Znwm", "TakeDamage"}, rest
        for want in ("0x18 Game.PlayerController.health : float", "0x1c Game.PlayerController.speed : float",
                     "0x0 Game.PlayerController.instance static : PlayerController", "0x0 Game.Vec.x", "0x4 Game.Vec.y",
                     "0x2c Game.PlayerController.currentWeapon : PlayerController",
                     "0x28 Game.PlayerController.reloadSnd : PlayerController<float>",
                     "0x30 Game.PlayerController.<Ammo>k__BackingField : int", "0x10 Game.Vec.playerDamage : float[]",
                     "0x8 Game.Vec.m_CurrentHP", "0xc Game.Vec.shipName",
                     "0x%x Game.PlayerController.TakeDamage()" % sym["TakeDamage"],
                     "0x%x Game.PlayerController.Settings.Update()" % sym["Update"],
                     "0x%x Helper.GetDamage()" % sym["Help"], "0x%x il2cpp_init" % sym["il2cpp_init"]):
            assert want in lines, (version, want, lines)
        assert not any("MaxHealth" in line or "Abstract" in line for line in lines), lines

        # Key offsets: player, aim and gun values only. No money, shop, sound, lambda or library names.
        kdir = saved_dir(dumper("keyoffsets", "com.test.game", OUT, unity_apk))
        assert os.listdir(kdir) == ["key_offsets.txt"], os.listdir(kdir)
        parts = sections(open(os.path.join(kdir, "key_offsets.txt")).read().split("\n"))
        want = {"[Player]": ["0x18 Game.PlayerController.health : float", "0x1c Game.PlayerController.speed : float",
                             "0x0 Game.PlayerController.instance static : PlayerController",
                             "0x10 Game.Vec.playerDamage : float[]",
                             "0x%x Game.PlayerController.TakeDamage()" % sym["TakeDamage"]],
                "[Aim]": ["0x20 Game.PlayerController.recoil : float"],
                "[Weapon]": ["0x2c Game.PlayerController.currentWeapon : PlayerController",
                             "0x30 Game.PlayerController.<Ammo>k__BackingField : int", "0x%x PlayerFire" % sym["PlayerFire"]],
                "[Other]": ["0x%x TakeDamage" % sym["TakeDamage"], "0x%x g_game" % sym["g_game"],
                            "0x%x _Z10GameUpdatev" % sym["_Z10GameUpdatev"]]}
        assert {k: sorted(v) for k, v in parts.items()} == {k: sorted(v) for k, v in want.items()}, (version, parts)

    # Unreadable metadata still leaves the library exports, and no stray copies.
    odir = saved_dir(dumper("offsets", "com.test.game", OUT, apk))
    text = open(os.path.join(odir, "offsets.txt")).read()
    assert os.listdir(odir) == ["offsets.txt"], os.listdir(odir)
    assert "il2cpp_init" in text and "PlayerController" not in text, text

    rel = os.path.relpath(fixed_path, OUT)
    assert any(r[0] == rel for r in rows(dumper("files", OUT, "com.test.game")))
    dumper("strings", OUT, rel)
    assert "il2cpp_init" in open(fixed_path + ".strings.txt").read().split("\n")

    victim = os.path.join(W, "victim")
    open(victim, "w").close()
    for bad in ("../victim", ".", "com.test.game/../.."):
        assert "outside" in dumper("delete", OUT, bad, ok=False), bad
    dumper("delete", OUT, victim, ok=False)   # Java joins an absolute child under OUT, so it stays inside
    assert os.path.exists(victim) and os.path.isdir(OUT)
    dumper("delete", OUT, "com.test.game")
    assert os.listdir(OUT) == []

    assert "not running" in dumper("maps", "com.not.running", OUT, ok=False)

    # Compare: the newest offsets.txt against the newest one from another game version.
    assert "two dumps" in dumper("compare", OUT, "com.test.game", ok=False)
    for stamp, version, body in (
            ("20260101-000000", "1.0", "0x18 A.health : float\n0x20 A.gone : int\n0x100 A.Fire()\n0x200 A.Fire()\n"),
            ("20260102-000000", "2.0", "0x1c A.health : float\n0x24 A.fresh : int\n0x100 A.Fire()\n0x200 A.Fire()\n"),
            ("20260103-000000", "2.0", "0x1c A.health : float\n0x24 A.fresh : int\n0x100 A.Fire()\n0x200 A.Fire()\n")):
        d = os.path.join(OUT, "com.test.game", stamp)
        os.makedirs(d)
        with open(os.path.join(d, "offsets.txt"), "w") as f:
            f.write("// com.test.game, Unity IL2CPP\n// version: %s (code 1)\n\n%s" % (version, body))
    text = dumper("compare", OUT, "com.test.game")
    assert "1 changed, 1 new, 1 gone" in text, text
    report = open(os.path.join(OUT, "com.test.game", "20260103-000000", "changes.txt")).read().split("\n")
    for line in ("[changed]", "A.health: 0x18 : float -> 0x1c : float", "[new]", "0x24 A.fresh : int",
                 "[gone]", "0x20 A.gone : int"):
        assert line in report, (line, report)
    assert "20260101-000000" in report[0], report
    dumper("delete", OUT, "com.test.game")

    # Short of RAM the dumper slows down, and it stops when the game exits instead of writing zeros.
    meminfo = os.path.join(W, "meminfo")
    with open(meminfo, "w") as f:
        f.write("MemTotal: 8000000 kB\nMemAvailable: 100000 kB\n")
    low = subprocess.Popen(["java", "-cp", CLASSES, "Dumper", "mem", "com.test.game", OUT],
                           stdout=subprocess.PIPE, text=True, env=dict(os.environ, DUMPER_MEMINFO=meminfo))
    seen = []
    for line in low.stdout:
        seen.append(line)
        if "low on memory" in line:
            game.kill()   # while the dumper is holding back
    assert low.wait() == 1 and any("game closed" in line for line in seen), seen
    print("OK: all dumper checks passed")
finally:
    game.kill()
    game.wait()
    shutil.rmtree(W, ignore_errors=True)
