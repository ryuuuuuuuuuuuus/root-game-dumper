import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Read-only game dumper. It never writes to the target process.
 * The panel runs it as root with app_process. Plain java also works on Linux, which the test uses.
 *
 * Output lines: "@p done total" is progress, "@d<TAB>..." is a data row, "@e text" is an error,
 * and anything else is log text.
 *
 * Commands:
 *   list [package...]                 running processes and their engine
 *   modules PROCESS                   loaded app libraries
 *   memsize PROCESS                   bytes a memory dump would write
 *   auto|meta PROCESS OUT [apk...]    engine dump / Unity metadata
 *   lib PROCESS OUT BASE|all          one library (hex base address) or all of them
 *   offsets PROCESS OUT [apk...]      offsets.txt only: exports, and Unity fields and methods
 *   keyoffsets PROCESS OUT [apk...]   key_offsets.txt only: player, aim and gun names
 *   mem|maps PROCESS OUT              app memory / memory map
 *   apk PROCESS OUT apk...            copy the APK files
 *   files OUT PROCESS                 list saved dumps
 *   compare OUT PROCESS               changes.txt: offsets that changed since an older dump
 *   strings|delete OUT PATH           PATH is relative to OUT
 */
public final class Dumper {

    static final class Region {
        final long start, end;
        final String perms, path;

        Region(long start, long end, String perms, String path) {
            this.start = start;
            this.end = end;
            this.perms = perms;
            this.path = path;
        }
    }

    /** An ELF image found in memory. */
    static final class Module {
        final String name;
        final long base, size, minVaddr, dynVaddr, dynSize;

        Module(String name, long base, long size, long minVaddr, long dynVaddr, long dynSize) {
            this.name = name;
            this.base = base;
            this.size = size;
            this.minVaddr = minVaddr;
            this.dynVaddr = dynVaddr;
            this.dynSize = dynSize;
        }
    }

    static final class Target implements Closeable {
        final int pid;
        final String process, pkg;
        final List<Region> regions;
        private final RandomAccessFile file;
        private final FileChannel mem;

        Target(int pid, String process) throws IOException {
            this.pid = pid;
            this.process = process;
            int colon = process.indexOf(':');
            this.pkg = colon < 0 ? process : process.substring(0, colon);
            this.regions = maps(pid);
            this.file = new RandomAccessFile("/proc/" + pid + "/mem", "r");
            this.mem = file.getChannel();
        }

        /** Fills buf with memory from addr. Unreadable pages become zero. Returns how many bytes failed. */
        int read(long addr, byte[] buf, int len) {
            if (exact(addr, buf, 0, len)) return 0;
            int failed = 0;
            for (int off = 0; off < len; ) {
                int n = (int) Math.min(len - off, 4096 - ((addr + off) & 4095));
                if (!exact(addr + off, buf, off, n)) {
                    Arrays.fill(buf, off, off + n, (byte) 0);
                    failed += n;
                }
                off += n;
            }
            return failed;
        }

        private boolean exact(long addr, byte[] buf, int off, int len) {
            ByteBuffer b = ByteBuffer.wrap(buf, off, len);
            try {
                while (b.hasRemaining()) {
                    if (mem.read(b, addr + b.position() - off) <= 0) return false;
                }
                return true;
            } catch (IOException | IllegalArgumentException e) {
                return false;
            }
        }

        /** False once the game has exited: a dead process has an empty command line. */
        boolean alive() {
            return process.equals(cmdline(new File("/proc/" + pid)));
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }

    public static void main(String[] args) {
        int code = 0;
        try {
            run(args);
        } catch (Throwable t) {   // the panel needs a message, not a stack trace
            say("@e " + (t.getMessage() == null ? t.toString() : t.getMessage()));
            code = 1;
        }
        System.out.flush();
        System.exit(code);
    }

    static void run(String[] a) throws IOException {
        String cmd = a[0];
        switch (cmd) {
            case "list":
                list(new HashSet<>(Arrays.asList(a).subList(1, a.length)));
                return;
            case "files":
                files(new File(a[1]), a[2]);
                return;
            case "compare":
                compare(new File(a[1]), a[2]);
                return;
            case "strings":
                strings(inside(new File(a[1]), a[2]));
                return;
            case "delete":
                delete(inside(new File(a[1]), a[2]));
                say("Deleted " + a[2]);
                return;
            default:
                break;
        }
        try (Target t = new Target(pidOf(a[1]), a[1])) {
            if (cmd.equals("modules")) {
                for (Module m : modules(t)) say("@d\t" + m.name + "\t" + Long.toHexString(m.base) + "\t" + m.size);
                return;
            }
            if (cmd.equals("memsize")) {
                say("@d\t" + total(memoryRegions(t)));
                return;
            }
            List<String> apks = new ArrayList<>(Arrays.asList(a).subList(Math.min(3, a.length), a.length));
            File dir = newDumpDir(new File(a[2]), t.process);
            List<Module> found = modules(t);
            StringBuilder info = new StringBuilder("process: " + t.process + "\npid: " + t.pid
                    + "\nengine: " + engine(found) + "\n");
            List<String> about = about(t.pkg);
            for (String line : about) info.append(line).append('\n');
            switch (cmd) {
                case "offsets":
                case "keyoffsets":
                    Offsets.write(t, dir, found, apks, about, cmd.equals("keyoffsets"));
                    say("Saved to " + dir);
                    return;   // offsets.txt only, no info.txt
                case "auto":
                    auto(t, dir, found, apks, info);
                    break;
                case "lib":
                    int dumped = 0;
                    for (Module m : found) {
                        if (a[3].equals("all") || a[3].equals(Long.toHexString(m.base))) {
                            dumpModule(t, m, dir, info);
                            dumped++;
                        }
                    }
                    if (dumped == 0) throw new IOException("library not found, refresh the list");
                    break;
                case "meta":
                    metadata(t, dir, apks, info);
                    break;
                case "mem":
                    saveMaps(t, dir);
                    dumpMemory(t, dir, info);
                    break;
                case "maps":
                    saveMaps(t, dir);
                    break;
                case "apk":
                    copyApks(apks, dir);
                    break;
                default:
                    throw new IOException("unknown command " + cmd);
            }
            write(new File(dir, "info.txt"), info.toString());
            say("Saved to " + dir);
        }
    }

    // ---- processes and maps ----

    static void list(Set<String> wanted) {
        File[] procs = new File("/proc").listFiles();
        if (procs == null) return;
        for (File d : procs) {
            if (!d.getName().matches("\\d+")) continue;
            String name = cmdline(d);
            if (name.isEmpty()) continue;
            int colon = name.indexOf(':');
            if (!wanted.isEmpty() && !wanted.contains(colon < 0 ? name : name.substring(0, colon))) continue;
            try (Target t = new Target(Integer.parseInt(d.getName()), name)) {
                say("@d\t" + name + "\t" + t.pid + "\t" + engine(modules(t)));
            } catch (IOException ignored) {
                // the process ended while we were reading it
            }
        }
    }

    private static String cmdline(File procDir) {
        try (InputStream in = new FileInputStream(new File(procDir, "cmdline"))) {
            byte[] b = new byte[256];
            int n = in.read(b), end = 0;
            while (end < n && b[end] != 0) end++;
            // The game controls this text and the panel reads our output line by line.
            return new String(b, 0, end, StandardCharsets.UTF_8).replaceAll("\\p{Cntrl}", "_");
        } catch (IOException e) {
            return "";
        }
    }

    static int pidOf(String process) throws IOException {
        File[] procs = new File("/proc").listFiles();
        if (procs != null) {
            for (File d : procs) {
                if (d.getName().matches("\\d+") && process.equals(cmdline(d))) return Integer.parseInt(d.getName());
            }
        }
        throw new IOException(process + " is not running");
    }

    static List<Region> maps(int pid) throws IOException {
        List<Region> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream("/proc/" + pid + "/maps"), StandardCharsets.UTF_8))) {
            for (String line; (line = r.readLine()) != null; ) {
                String[] p = line.split("\\s+", 6);
                int dash = p[0].indexOf('-');
                long start = Long.parseUnsignedLong(p[0].substring(0, dash), 16);
                long end = Long.parseUnsignedLong(p[0].substring(dash + 1), 16);
                if (start < 0 || end < 0) continue;   // kernel addresses such as vsyscall
                out.add(new Region(start, end, p[1], p.length > 5 ? p[5] : ""));
            }
        }
        return out;
    }

    static boolean readable(Region r) {
        if (r.perms.charAt(0) != 'r' || r.path.startsWith("[vvar")) return false;
        // Reading GPU and other device memory can fault or hang the driver.
        if (r.path.contains("dmabuf")) return false;
        return !r.path.startsWith("/dev/") || r.path.startsWith("/dev/ashmem") || r.path.startsWith("/dev/zero");
    }

    /** True for Android's own files and for other apps' code, such as WebView. */
    static boolean foreign(String path, String pkg) {
        for (String p : new String[] {"/system", "/apex/", "/vendor/", "/product/", "/odm/",
                "/data/dalvik-cache/", "/usr/", "/lib", "[vdso"}) {
            if (path.startsWith(p)) return true;
        }
        if (path.endsWith(".odex") || path.endsWith(".oat") || path.endsWith(".vdex") || path.endsWith(".art")) return true;
        return path.startsWith("/data/app/") && !path.contains(pkg);
    }

    // ---- libraries ----

    /** Finds ELF images by their magic, so libraries mapped straight from an APK are found too. */
    static List<Module> modules(Target t) {
        List<Module> out = new ArrayList<>();
        byte[] magic = new byte[4];
        for (Region r : t.regions) {
            if (!readable(r) || foreign(r.path, t.pkg)) continue;
            if (t.read(r.start, magic, 4) != 0 || magic[0] != 0x7f || magic[1] != 'E'
                    || magic[2] != 'L' || magic[3] != 'F') continue;
            Module m = parseElf(t, r);
            if (m != null && executes(t, r, m.size)) out.add(m);
        }
        return out;
    }

    /** A loaded library has code in it. A plain file mapping of the same .so does not. */
    private static boolean executes(Target t, Region head, long size) {
        for (Region r : t.regions) {
            if (r.start >= head.start && r.start < head.start + size && r.perms.charAt(2) == 'x'
                    && (r.path.equals(head.path) || r.path.isEmpty() || r.path.startsWith("[anon"))) return true;
        }
        return false;
    }

    // shortcut: ELF64 only, add ELF32 if a 32-bit game ever matters (this phone's CPU is 64-bit).
    private static Module parseElf(Target t, Region r) {
        byte[] h = new byte[64];
        if (t.read(r.start, h, 64) != 0 || h[4] != 2 || h[5] != 1) return null;
        ByteBuffer eh = le(h);
        long phoff = eh.getLong(32);
        int phentsize = eh.getShort(54) & 0xffff, phnum = eh.getShort(56) & 0xffff;
        if (phentsize != 56 || phnum == 0 || phnum > 128 || phoff < 64 || phoff > 0x10000) return null;
        byte[] ph = new byte[phnum * 56];
        if (t.read(r.start + phoff, ph, ph.length) != 0) return null;
        ByteBuffer p = le(ph);
        long min = Long.MAX_VALUE, max = 0, dynVaddr = -1, dynSize = 0;
        for (int o = 0; o < ph.length; o += 56) {
            long vaddr = p.getLong(o + 16), memsz = p.getLong(o + 40);
            if (p.getInt(o) == 1) {          // PT_LOAD
                min = Math.min(min, vaddr & ~0xfffL);
                max = Math.max(max, vaddr + memsz);
            } else if (p.getInt(o) == 2) {   // PT_DYNAMIC
                dynVaddr = vaddr;
                dynSize = memsz;
            }
        }
        long size = max - min;
        if (size <= 0 || size > 2L << 30) return null;
        String name = r.path.endsWith(".so") ? r.path.substring(r.path.lastIndexOf('/') + 1)
                : soname(t, r.start - min, dynVaddr, dynSize);
        return new Module(safe(name == null ? "elf_" + Long.toHexString(r.start) + ".so" : name), r.start, size, min, dynVaddr, dynSize);
    }

    private static String soname(Target t, long bias, long dynVaddr, long dynSize) {
        Map<Long, Long> d = dynamic(t, bias, dynVaddr, dynSize);
        Long strtab = d.get(5L), name = d.get(14L);   // DT_STRTAB, DT_SONAME
        if (strtab == null || name == null) return null;
        byte[] s = new byte[128];
        t.read(pointer(bias, strtab) + name, s, s.length);
        int n = 0;
        while (n < s.length && s[n] != 0) n++;
        return n == 0 ? null : new String(s, 0, n, StandardCharsets.UTF_8);
    }

    /** A library's dynamic table, tag to value. Empty if it cannot be read. */
    static Map<Long, Long> dynamic(Target t, long bias, long vaddr, long size) {
        Map<Long, Long> out = new HashMap<>();
        if (vaddr < 0 || size <= 0 || size > 0x4000) return out;
        byte[] d = new byte[(int) size];
        if (t.read(bias + vaddr, d, d.length) != 0) return out;
        ByteBuffer b = le(d);
        for (int o = 0; o + 16 <= d.length && b.getLong(o) != 0; o += 16) out.put(b.getLong(o), b.getLong(o + 8));
        return out;
    }

    /** A pointer from the dynamic table: bionic keeps offsets, glibc has made them addresses. */
    static long pointer(long bias, long value) {
        return Long.compareUnsigned(value, bias) < 0 ? value + bias : value;
    }

    /** Names come from the target process, so drop anything that could leave the output folder. */
    static String safe(String s) {
        String c = s.replaceAll("[^A-Za-z0-9._+-]", "_");
        while (c.startsWith(".")) c = c.substring(1);
        if (c.length() > 100) c = c.substring(c.length() - 100);
        return c.isEmpty() ? "unnamed" : c;
    }

    private static final String[][] ENGINES = {
            {"libil2cpp.so", "Unity IL2CPP"}, {"libmonobdwgc-2.0.so", "Unity Mono"}, {"libmono.so", "Unity Mono"},
            {"libUE4.so", "Unreal 4"}, {"libUnreal.so", "Unreal 5"}, {"libcocos2dcpp.so", "Cocos2d-x"},
            {"libcocos2dlua.so", "Cocos Lua"}, {"libcocos2djs.so", "Cocos JS"}, {"libcocos.so", "Cocos Creator"},
            {"libgodot_android.so", "Godot"}, {"libdmengine.so", "Defold"}, {"libyoyo.so", "GameMaker"},
            {"libflutter.so", "Flutter"}};

    static String engine(List<Module> modules) {
        for (String[] e : ENGINES) {
            for (Module m : modules) if (m.name.equals(e[0])) return e[1];
        }
        return "Native";
    }

    static boolean engineLib(String name) {
        for (String[] e : ENGINES) if (name.equals(e[0])) return true;
        return name.equals("libapp.so");   // Flutter's compiled Dart code
    }

    static void auto(Target t, File dir, List<Module> found, List<String> apks, StringBuilder info) throws IOException {
        saveMaps(t, dir);
        String engine = engine(found);
        for (Module m : found) {
            if (engine.equals("Native") || engineLib(m.name)) dumpModule(t, m, dir, info);
        }
        if (engine.equals("Unity IL2CPP")) {
            // Searching memory pulls swapped pages back into the game, so skip it when the APK copy will do.
            if (fromApks(apks, dir, false)) say("Skipped the memory search. Tap Unity metadata to run it");
            else metadata(t, dir, Collections.<String>emptyList(), info);
        }
        if (engine.equals("Unity Mono")) fromApks(apks, dir, true);
        if (found.isEmpty()) say("No app libraries found. Try Memory.");
    }

    /**
     * Writes two copies: NAME.dump.so is the untouched memory image (what Il2CppDumper wants),
     * NAME.fixed.so has its headers and pointers rebased so IDA or Ghidra can open it.
     */
    static void dumpModule(Target t, Module m, File dir, StringBuilder info) throws IOException {
        String stem = m.name.endsWith(".so") ? m.name.substring(0, m.name.length() - 3) : m.name;
        if (new File(dir, stem + ".dump.so").exists()) stem += "_" + Long.toHexString(m.base);
        File raw = new File(dir, stem + ".dump.so"), fixed = new File(dir, stem + ".fixed.so");
        needSpace(dir, m.size * 2);
        say("Dumping " + m.name + " (" + mb(m.size) + ")");
        expect(m.size);
        try (OutputStream out = new FileOutputStream(raw)) {
            copyMemory(t, m.base, m.size, out);
        }
        fix(raw, fixed, m.base, m.size, m.minVaddr);
        info.append("\n").append(m.name).append("  base 0x").append(Long.toHexString(m.base))
                .append("  size 0x").append(Long.toHexString(m.size))
                .append("\n  Il2CppDumper: ").append(raw.getName()).append(", dump address ").append(Long.toHexString(m.base))
                .append("\n  IDA or Ghidra: ").append(fixed.getName()).append("\n");
    }

    private static void copyMemory(Target t, long addr, long len, OutputStream out) throws IOException {
        byte[] buf = new byte[1 << 20];
        long failed = 0;
        for (long done = 0; done < len; ) {
            int n = (int) Math.min(buf.length, len - done);
            pace(n);
            int lost = t.read(addr + done, buf, n);
            if (lost == n && !t.alive()) throw new IOException("the game closed during the dump");
            failed += lost;
            out.write(buf, 0, n);
            settle(out, n);
            done += n;
            advance(n);
        }
        if (failed == len) throw new IOException("memory could not be read, did the game close?");
        if (failed > 0) say(mb(failed) + " unreadable, filled with zeros");
    }

    static void fix(File raw, File fixed, long base, long size, long minVaddr) throws IOException {
        copyFile(raw, fixed);
        try (RandomAccessFile f = new RandomAccessFile(fixed, "rw")) {
            byte[] h = new byte[64];
            f.readFully(h);
            ByteBuffer eh = le(h);
            long phoff = eh.getLong(32);
            int phnum = eh.getShort(56) & 0xffff;
            eh.putLong(40, 0).putShort(60, (short) 0).putShort(62, (short) 0);   // section headers are not in memory
            f.seek(0);
            f.write(h);
            byte[] ph = new byte[phnum * 56];
            f.seek(phoff);
            f.readFully(ph);
            ByteBuffer p = le(ph);
            for (int o = 0; o < ph.length; o += 56) {
                long vaddr = p.getLong(o + 16);
                p.putLong(o + 8, Math.max(0, vaddr - minVaddr));       // p_offset follows the memory layout
                if (p.getInt(o) == 1) p.putLong(o + 32, p.getLong(o + 40));   // p_filesz = p_memsz
            }
            f.seek(phoff);
            f.write(ph);
            // shortcut: rebases every 8-byte value pointing inside the module, which covers all relocation
            // formats. A plain number that happens to fall in that range would change too.
            byte[] buf = new byte[1 << 20];
            for (int o = 0; o < ph.length; o += 56) {
                if (p.getInt(o) != 1 || (p.getInt(o + 4) & 2) == 0) continue;   // writable PT_LOAD only
                long at = (p.getLong(o + 16) - minVaddr + 7) & ~7L;
                long end = Math.min(p.getLong(o + 16) - minVaddr + p.getLong(o + 40), f.length());
                while (at + 8 <= end) {
                    int n = (int) Math.min(buf.length, end - at) & ~7;
                    f.seek(at);
                    f.readFully(buf, 0, n);
                    ByteBuffer b = le(buf);
                    for (int i = 0; i < n; i += 8) {
                        long v = b.getLong(i);
                        if (v >= base && v < base + size) b.putLong(i, v - base + minVaddr);
                    }
                    f.seek(at);
                    f.write(buf, 0, n);
                    at += n;
                }
            }
        }
    }

    // ---- Unity ----

    static void metadata(Target t, File dir, List<String> apks, StringBuilder info) throws IOException {
        say("Searching memory for Unity metadata");
        List<Region> regions = memoryRegions(t);
        expect(total(regions));
        byte[] buf = new byte[1 << 22];
        Set<Long> saved = new HashSet<>();   // checksum of each copy kept
        for (Region r : regions) {
            for (long at = r.start; at < r.end; at += buf.length) {
                int n = (int) Math.min(buf.length, r.end - at);
                pace(n);
                if (t.read(at, buf, n) == n && !t.alive()) throw new IOException("the game closed during the dump");
                ByteBuffer b = le(buf);
                for (int i = 0; i + 4 <= n; i += 4) {
                    if (b.getInt(i) != 0xFAB11BAF) continue;
                    byte[] head = new byte[4096];
                    t.read(at + i, head, head.length);
                    long size = metadataSize(head);
                    if (size == 0 || saved.size() >= 4) continue;
                    needSpace(dir, size);
                    CRC32 crc = new CRC32();
                    File out = new File(dir, "global-metadata_" + Long.toHexString(at + i) + ".dat");
                    try (OutputStream o = new BufferedOutputStream(new FileOutputStream(out))) {
                        byte[] chunk = new byte[1 << 20];
                        for (long done = 0; done < size; done += chunk.length) {
                            int len = (int) Math.min(chunk.length, size - done);
                            t.read(at + i + done, chunk, len);
                            crc.update(chunk, 0, len);
                            o.write(chunk, 0, len);
                        }
                    }
                    if (!saved.add(crc.getValue())) {   // an identical copy is already saved
                        out.delete();
                        continue;
                    }
                    say("Found metadata v" + le(head).getInt(4) + " (" + mb(size) + ")");
                    int version = le(head).getInt(4);
                    info.append("\n").append(out.getName()).append("  version ").append(version).append("\n");
                    if (version >= 39) info.append("  Version 39 and newer: use Il2CppInspectorRedux.\n");
                }
                advance(n);
            }
        }
        if (saved.isEmpty()) say("Not in memory. The game may erase the header after loading.");
        fromApks(apks, dir, false);
    }

    /** Length of the metadata whose header is in h, or 0 if this is not a real header. */
    static long metadataSize(byte[] h) {
        ByteBuffer b = le(h);
        int version = b.getInt(4), header = b.getInt(8);
        int entry = version >= 38 ? 12 : 8;   // v38 added an item count to every table
        if (version < 16 || version > 200 || header < 40 || header > h.length || (header - 8) % entry != 0) return 0;
        long total = header;
        for (int p = 8; p < header; p += entry) {
            long end = (b.getInt(p) & 0xffffffffL) + (b.getInt(p + 4) & 0xffffffffL);
            if (end > 1L << 30) return 0;
            total = Math.max(total, end);
        }
        return total;
    }

    /**
     * Copies the on-disk Unity files: global-metadata.dat, and the game DLLs for Mono games.
     * True if it copied metadata that is not encrypted.
     */
    static boolean fromApks(List<String> apks, File dir, boolean dlls) throws IOException {
        boolean readable = false;
        for (String apk : apks) {
            try (ZipFile zip = new ZipFile(apk)) {
                for (java.util.Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                    ZipEntry z = e.nextElement();
                    String n = z.getName();
                    File out;
                    if (n.equals("assets/bin/Data/Managed/Metadata/global-metadata.dat")) {
                        out = new File(dir, "global-metadata_apk.dat");
                    } else if (dlls && n.startsWith("assets/bin/Data/Managed/") && n.endsWith(".dll")) {
                        out = new File(dir, safe(n.substring(n.lastIndexOf('/') + 1)));
                    } else {
                        continue;
                    }
                    needSpace(dir, z.getSize());
                    try (InputStream in = zip.getInputStream(z); OutputStream o = new FileOutputStream(out)) {
                        copy(in, o);
                    }
                    if (out.getName().equals("global-metadata_apk.dat")) {
                        byte[] m = new byte[4096];
                        try (RandomAccessFile f = new RandomAccessFile(out, "r")) {
                            f.read(m);
                        }
                        readable = le(m).getInt(0) == 0xFAB11BAF && metadataSize(m) > 0;
                        say(readable ? "Copied metadata from the APK"
                                : "The APK metadata is encrypted, use the copy from memory");
                    }
                }
            }
        }
        return readable;
    }

    // ---- memory, maps, APK ----

    static List<Region> memoryRegions(Target t) {
        List<Region> out = new ArrayList<>();
        for (Region r : t.regions) {
            // The Java heap and JIT caches are large and hold no engine code or data.
            boolean java = r.path.startsWith("[anon:dalvik") || r.path.startsWith("/memfd:jit");
            if (!java && readable(r) && !foreign(r.path, t.pkg)) out.add(r);
        }
        return out;
    }

    static long total(List<Region> regions) {
        long n = 0;
        for (Region r : regions) n += r.end - r.start;
        return n;
    }

    static void dumpMemory(Target t, File dir, StringBuilder info) throws IOException {
        List<Region> regions = memoryRegions(t);
        long bytes = total(regions);
        needSpace(dir, bytes);
        File out = new File(dir, "memory");
        mkdirs(out);
        say("Dumping " + regions.size() + " regions (" + mb(bytes) + ")");
        expect(bytes);
        int skipped = 0;
        for (Region r : regions) {
            File f = new File(out, Long.toHexString(r.start) + "-" + Long.toHexString(r.end) + ".bin");
            try (OutputStream o = new FileOutputStream(f)) {
                copyMemory(t, r.start, r.end - r.start, o);
            } catch (IOException e) {
                if (!e.getMessage().startsWith("memory could not")) throw e;
                f.delete();
                skipped++;
            }
        }
        info.append("\nmemory/: one file per region, named start-end. maps.txt says what each one is.\n");
        if (skipped > 0) say(skipped + " regions could not be read");
    }

    static void saveMaps(Target t, File dir) throws IOException {
        try (InputStream in = new FileInputStream("/proc/" + t.pid + "/maps");
             OutputStream out = new FileOutputStream(new File(dir, "maps.txt"))) {
            copy(in, out);
        }
    }

    static void copyApks(List<String> apks, File dir) throws IOException {
        if (apks.isEmpty()) throw new IOException("no APK files given");
        long bytes = 0;
        for (String a : apks) bytes += new File(a).length();
        needSpace(dir, bytes);
        for (String a : apks) {
            say("Copying " + new File(a).getName());
            copyFile(new File(a), new File(dir, safe(new File(a).getName())));
        }
    }

    // ---- the installed game ----

    private static final String DUMPSYS =   // the test points this at a fake one
            System.getenv().getOrDefault("DUMPER_DUMPSYS", "/system/bin/dumpsys");

    /** Version, ABI, metadata version and split APKs, as far as Android and the APKs tell. */
    static List<String> about(String pkg) {
        List<String> out = new ArrayList<>();
        String dir = null, version = null, code = null;
        try {
            Process p = new ProcessBuilder(DUMPSYS, "package", pkg).redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = r.readLine()) != null; ) {
                    String s = line.trim();
                    if (dir == null && s.startsWith("codePath=")) dir = s.substring(9);
                    if (version == null && s.startsWith("versionName=")) version = s.substring(12);
                    if (code == null && s.startsWith("versionCode=")) code = s.substring(12).split(" ")[0];
                }
            }
            p.waitFor();
        } catch (IOException | InterruptedException e) {
            return out;
        }
        if (version != null) out.add("version: " + version + " (code " + code + ")");
        File[] apks = dir == null ? null : new File(dir).listFiles((d, name) -> name.endsWith(".apk"));
        if (apks == null || apks.length == 0) return out;
        Arrays.sort(apks);
        Set<String> abis = new TreeSet<>();
        String metadata = null;
        List<String> names = new ArrayList<>();
        for (File apk : apks) {
            names.add(apk.getName());
            try (ZipFile zip = new ZipFile(apk)) {
                for (java.util.Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                    ZipEntry z = e.nextElement();
                    String n = z.getName();
                    if (n.startsWith("lib/") && n.endsWith(".so")) abis.add(n.split("/")[1]);
                    if (!n.equals("assets/bin/Data/Managed/Metadata/global-metadata.dat")) continue;
                    byte[] head = new byte[8];
                    try (InputStream in = zip.getInputStream(z)) {
                        new java.io.DataInputStream(in).readFully(head);
                    }
                    ByteBuffer b = le(head);
                    metadata = b.getInt(0) == 0xFAB11BAF ? String.valueOf(b.getInt(4)) : "encrypted";
                }
            } catch (IOException ignored) {
                // an APK this cannot read says nothing
            }
        }
        if (!abis.isEmpty()) out.add("abi: " + String.join(", ", abis));
        if (metadata != null) out.add("unity metadata: " + metadata);
        out.add("split APK: " + (apks.length > 1 ? "yes (" + String.join(", ", names) + ")" : "no"));
        return out;
    }

    // ---- comparing dumps ----

    /** Writes changes.txt: the newest offsets against those of the newest other game version, else the one before. */
    static void compare(File root, String process) throws IOException {
        File[] dumps = new File(root, safe(process)).listFiles(File::isDirectory);
        if (dumps == null) dumps = new File[0];
        Arrays.sort(dumps, Collections.reverseOrder());
        for (String name : new String[] {"offsets.txt", "key_offsets.txt"}) {
            List<File> have = new ArrayList<>();
            for (File d : dumps) if (new File(d, name).isFile()) have.add(new File(d, name));
            if (have.size() < 2) continue;
            File now = have.get(0), then = have.get(1);
            for (File f : have.subList(1, have.size())) {
                if (!gameVersion(f).equals(gameVersion(now))) {
                    then = f;
                    break;
                }
            }
            report(then, now);
            return;
        }
        throw new IOException("need two dumps of this game made with Offsets only, or two with Key offsets");
    }

    private static String gameVersion(File f) throws IOException {
        try (BufferedReader r = Files.newBufferedReader(f.toPath())) {
            for (String line; (line = r.readLine()) != null && line.startsWith("//"); ) {
                if (line.startsWith("// version: ")) return line;
            }
        }
        return "";
    }

    /** Name to its offsets (with type), several for overloaded methods. */
    private static Map<String, List<String>> offsetsIn(File f) throws IOException {
        Map<String, List<String>> out = new TreeMap<>();
        for (String line : Files.readAllLines(f.toPath())) {
            int space = line.indexOf(' ');
            if (!line.startsWith("0x") || space < 0) continue;
            int colon = line.indexOf(" : ");
            String name = line.substring(space + 1, colon < 0 ? line.length() : colon);
            out.computeIfAbsent(name, k -> new ArrayList<>())
                    .add(line.substring(0, space) + (colon < 0 ? "" : line.substring(colon)));
        }
        for (List<String> values : out.values()) Collections.sort(values);
        return out;
    }

    private static void report(File then, File now) throws IOException {
        Map<String, List<String>> old = offsetsIn(then), fresh = offsetsIn(now);
        List<String> changed = new ArrayList<>(), added = new ArrayList<>(), gone = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : fresh.entrySet()) {
            List<String> was = old.get(e.getKey());
            if (was == null) listed(added, e.getKey(), e.getValue());
            else if (!was.equals(e.getValue())) {
                changed.add(e.getKey() + ": " + String.join(", ", was) + " -> " + String.join(", ", e.getValue()));
            }
        }
        for (Map.Entry<String, List<String>> e : old.entrySet()) {
            if (!fresh.containsKey(e.getKey())) listed(gone, e.getKey(), e.getValue());
        }
        File out = new File(now.getParentFile(), "changes.txt");
        List<String> text = new ArrayList<>();
        text.add("// " + then.getParentFile().getName() + " -> " + now.getParentFile().getName() + ", " + now.getName());
        text.add("\n[changed]");
        text.addAll(changed);
        text.add("\n[new]");
        text.addAll(added);
        text.add("\n[gone]");
        text.addAll(gone);
        Files.write(out.toPath(), text);
        say(changed.size() + " changed, " + added.size() + " new, " + gone.size() + " gone");
        say("Saved to " + out);
    }

    private static void listed(List<String> to, String name, List<String> values) {
        for (String v : values) {
            int colon = v.indexOf(" : ");
            to.add(colon < 0 ? v + " " + name : v.substring(0, colon) + " " + name + v.substring(colon));
        }
    }

    // ---- saved dumps ----

    static File newDumpDir(File root, String process) throws IOException {
        String base = safe(process) + "/" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File dir = new File(root, base);
        for (int i = 2; dir.exists(); i++) dir = new File(root, base + "-" + i);
        mkdirs(dir);
        return dir;
    }

    /** Resolves rel under root and refuses anything that lands outside it. Delete runs as root. */
    static File inside(File root, String rel) throws IOException {
        File f = new File(root, rel).getCanonicalFile();
        if (!f.getPath().startsWith(root.getCanonicalPath() + File.separator)) {
            throw new IOException("path is outside the dump folder");
        }
        return f;
    }

    static void delete(File f) throws IOException {
        File[] kids = Files.isSymbolicLink(f.toPath()) ? null : f.listFiles();
        if (kids != null) for (File k : kids) delete(k);
        if (!f.delete()) throw new IOException("could not delete " + f.getName());
    }

    static void files(File root, String process) {
        File[] dumps = new File(root, safe(process)).listFiles(File::isDirectory);
        if (dumps == null) return;
        Arrays.sort(dumps, Collections.reverseOrder());   // newest dump first
        for (File dump : dumps) {
            File[] kids = dump.listFiles();
            if (kids == null) continue;
            Arrays.sort(kids);
            for (File k : kids) {
                String rel = safe(process) + "/" + dump.getName() + "/" + k.getName();
                say("@d\t" + rel + (k.isDirectory() ? "/\t" + size(k) : "\t" + k.length()));
            }
        }
    }

    private static long size(File dir) {
        long n = 0;
        File[] kids = dir.listFiles();
        if (kids != null) for (File k : kids) n += k.isDirectory() ? size(k) : k.length();
        return n;
    }

    /** Writes every run of 5 or more printable ASCII characters to FILE.strings.txt. */
    static void strings(File f) throws IOException {
        if (!f.isFile()) throw new IOException("pick a file, not a folder");
        File out = new File(f.getPath() + ".strings.txt");
        needSpace(f.getParentFile(), f.length());
        expect(f.length());
        try (InputStream in = new BufferedInputStream(new FileInputStream(f));
             OutputStream o = new BufferedOutputStream(new FileOutputStream(out))) {
            byte[] buf = new byte[1 << 16], run = new byte[4096];
            int len = 0;
            for (int n; (n = in.read(buf)) > 0; advance(n)) {
                for (int i = 0; i < n; i++) {
                    if (buf[i] >= 32 && buf[i] < 127 && len < run.length) {
                        run[len++] = buf[i];
                    } else {
                        if (len >= 5) {
                            o.write(run, 0, len);
                            o.write('\n');
                        }
                        len = 0;
                    }
                }
            }
            if (len >= 5) o.write(run, 0, len);
        }
        say("Saved " + out.getName());
    }

    // ---- going easy on the game ----

    // Reading a swapped-out page brings it back into the game's RAM. Dumping gigabytes flat out can
    // leave the phone so short of memory that Android kills the game.
    private static final long PACE_EVERY = 8L << 20, SYNC_EVERY = 32L << 20, CRITICAL = 256L << 20;
    private static final String MEMINFO =   // the test points this at a fake file
            System.getenv().getOrDefault("DUMPER_MEMINFO", "/proc/meminfo");
    private static long unpaced = PACE_EVERY, unsynced, floor = -1;
    private static boolean toldLow;

    /** Total and available RAM in bytes, zeros if unknown. */
    private static long[] ram() {
        long[] out = new long[2];
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(MEMINFO), StandardCharsets.US_ASCII))) {
            for (String line; (line = r.readLine()) != null; ) {
                String[] p = line.split("\\s+");
                if (p[0].equals("MemTotal:")) out[0] = Long.parseLong(p[1]) << 10;
                else if (p[0].equals("MemAvailable:")) out[1] = Long.parseLong(p[1]) << 10;
            }
        } catch (IOException | RuntimeException ignored) {
            // dump at full speed if it cannot be read
        }
        return out;
    }

    /** Call before reading game memory. Holds back, up to 3 s per 8 MB, while RAM is short. */
    static void pace(long bytes) {
        unpaced += bytes;
        if (unpaced < PACE_EVERY) return;
        unpaced = 0;
        long[] now = ram();
        if (now[1] == 0) return;
        if (floor < 0) floor = Math.max(CRITICAL, Math.min(now[0] / 10, now[1] / 4 * 3));
        for (int waited = 0; now[1] < floor && waited < 3000; waited += 200, now = ram()) {
            if (!toldLow) say("Phone is low on memory, dumping slowly");
            toldLow = true;
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Sends written data on to storage now and then, so it does not pile up in RAM. */
    private static void settle(OutputStream out, long bytes) {
        unsynced += bytes;
        if (unsynced < SYNC_EVERY || !(out instanceof FileOutputStream)) return;
        unsynced = 0;
        try {
            ((FileOutputStream) out).getFD().sync();
        } catch (IOException ignored) {
            // only an optimisation
        }
    }

    // ---- small helpers ----

    private static long done, expected, shown;

    static void expect(long bytes) {
        done = 0;
        expected = bytes;
        shown = 0;
    }

    static void advance(long n) throws IOException {
        done += n;
        long now = System.currentTimeMillis();
        if (now - shown < 150 && done < expected) return;
        shown = now;
        System.out.println("@p " + done + " " + expected);
        if (System.out.checkError()) throw new IOException("cancelled");   // the panel closed the pipe
    }

    static void say(String s) {
        System.out.println(s);
        System.out.flush();
    }

    static String mb(long bytes) {
        return bytes < 1 << 20 ? (bytes + 1023) / 1024 + " KB" : String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
    }

    private static ByteBuffer le(byte[] b) {
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void needSpace(File dir, long bytes) throws IOException {
        long free = dir.getUsableSpace();
        if (free < bytes + (64L << 20)) throw new IOException("not enough storage: need " + mb(bytes) + ", free " + mb(free));
    }

    private static void mkdirs(File d) throws IOException {
        if (!d.isDirectory() && !d.mkdirs()) throw new IOException("cannot create " + d);
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[1 << 16];
        for (int n; (n = in.read(buf)) > 0; ) {
            out.write(buf, 0, n);
            settle(out, n);
        }
    }

    private static void copyFile(File from, File to) throws IOException {
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            copy(in, out);
        }
    }

    private static void write(File f, String text) throws IOException {
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }
}
