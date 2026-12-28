import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The "offsets" and "keyoffsets" commands: each writes one text file and nothing else.
 * Libraries give their exported symbols. Unity IL2CPP also gives every field and method, found the way
 * Il2CppDumper finds them: names from global-metadata.dat, addresses from tables inside libil2cpp.so.
 */
final class Offsets {

    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}");

    // key_offsets.txt keeps a field or method about the player, aim or guns: its name says one of WHAT,
    // and its class, or another word of its name, says one of WHO.
    private static final Set<String> WHO = set("player character hero actor unit enemy boss npc zombie ai bot gun weapon "
            + "aim ironsights camera health stats combat damageable bullet projectile grenade fps");
    private static final Set<String> WHAT = set("health hp hit damage dmg armor shield god invincible invulnerable dead "
            + "alive stamina speed velocity jump jumping ammo bullet clip mag magazine reload reloading fire firing "
            + "shot shoot shooting recoil spread sway accuracy kick kickback range aim aiming zoom crosshair "
            + "sensitivity fov yaw pitch head");
    // Menus, shops, sounds and effects are left out, and so are names that point at an asset or a widget.
    private static final Set<String> SKIP = set("ui hud menu panel button text popup shop skin reward audio sound music "
            + "sfx effect particle vfx preview");
    private static final Set<String> ASSET = set("snd vol volume anim animation animator prefab transform obj object "
            + "component sprite texture mesh material renderer txt slider img image icon color ref");
    // The fields that lead to those objects.
    private static final Set<String> ROOTS = set("weapon currentweapon instance localplayer");
    // Not the game's own: C libraries inside native games (raylib's camera calls too), C++'s std, il2cpp's API.
    private static final Pattern LIBRARY = Pattern.compile(
            "(ma_|drwav|drmp3|stb|jar_|qoa|cgltf|par_shapes|rl[A-Z]|(Get|Update)?Camera|_Z(T.)?N?K?St|il2cpp_"
            + "|_Zn[wa]|_Zd[la]|_Z(T.)?N?K?10__cxxabiv).*|_ZT[IS]P?K?D?[a-z]");
    // The sections of key_offsets.txt, and the words that put a name in one of them.
    private static final String[] GROUPS = {"Player", "Aim", "Weapon", "Enemy", "Other"};
    private static final Set<String> ENEMY = set("enemy boss npc zombie ai bot");
    private static final Set<String> AIM = set("aim aiming ironsights zoom crosshair sensitivity fov yaw pitch "
            + "recoil spread sway accuracy kick kickback camera");
    private static final Set<String> GUN = set("gun weapon ammo bullet clip mag magazine reload reloading fire firing "
            + "shot shoot shooting projectile grenade");
    private static final Set<String> PLAYER = set("player character hero actor local fps");
    private static final String[] PLAIN = {"bool", "char", "sbyte", "byte", "short", "ushort", "int", "uint", "long",
            "ulong", "float", "double", "string"};   // Il2CppTypeEnum 2 to 14
    // Splits takeDamage, m_CurrentHP and _ZN6Player9getHealthEv into their words.
    private static final Pattern WORDS = Pattern.compile("[^A-Za-z]+|(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])");

    /** keyOnly keeps just the names about the player, aim and guns, in key_offsets.txt. */
    static void write(Dumper.Target t, File dir, List<Dumper.Module> found, List<String> apks, List<String> about,
            boolean keyOnly) throws IOException {
        Map<String, List<String>> groups = keyOnly ? new HashMap<>() : null;
        String engine = Dumper.engine(found), file = keyOnly ? "key_offsets.txt" : "offsets.txt";
        try (PrintWriter out = new PrintWriter(new File(dir, file), "UTF-8")) {
            out.println("// " + t.process + ", " + engine);
            for (String line : about) out.println("// " + line);
            if (keyOnly) out.println("// Only player, aim and gun names: health, damage, ammo, reload, recoil, spread, speed and the like.");
            out.println("// Methods and exports: from the library base. Fields: from the start of the object,");
            out.println("// or of the class's static data when marked static.");
            for (Dumper.Module m : found) {
                if (m.name.equals("libil2cpp.so")) unity(t, m, dir, apks, out, groups);
                if (engine.equals("Native") || Dumper.engineLib(m.name)) exports(t, m, out, groups);
            }
            for (String group : keyOnly ? GROUPS : new String[0]) {
                if (!groups.containsKey(group)) continue;
                out.println("\n[" + group + "]");
                for (String line : groups.get(group)) out.println(line);
            }
            if (out.checkError()) throw new IOException("could not write " + file);
        }
        if (found.isEmpty()) Dumper.say("No app libraries found. Try Memory.");
        if (engine.equals("Unity Mono")) Dumper.say("Unity Mono keeps its offsets in DLLs: use Auto dump for them");
    }

    private static Set<String> set(String words) {
        return new HashSet<>(Arrays.asList(words.split(" ")));
    }

    /** The name's words, in lower case. */
    private static List<String> words(String name) {
        List<String> words = new ArrayList<>();
        for (String word : WORDS.split(name)) {
            if (!word.isEmpty()) words.add(word.toLowerCase(Locale.US));
        }
        return words;
    }

    private static boolean has(Set<String> set, String word) {
        return set.contains(word) || word.endsWith("s") && set.contains(word.substring(0, word.length() - 1));
    }

    private static boolean any(Set<String> set, List<String> words) {
        for (String word : words) {
            if (has(set, word)) return true;
        }
        return false;
    }

    /** Whether Key offsets keeps this field or method of a class. */
    static boolean isKey(String type, String member, boolean method) {
        List<String> of = words(type), words = words(member);
        // Names starting with "<" are the compiler's own classes and lambdas.
        if (type.startsWith("<") || method && member.startsWith("<")
                || any(SKIP, of) || any(SKIP, words) || any(ASSET, words)) return false;
        boolean who = any(WHO, of);
        // m_CurrentWeapon and s_Instance count as currentweapon and instance.
        int from = words.size() > 1 && (words.get(0).equals("m") || words.get(0).equals("s")) ? 1 : 0;
        if (!method && who && ROOTS.contains(String.join("", words.subList(from, words.size())))) return true;
        for (int i = 0; i < words.size(); i++) {
            if (!has(WHAT, words.get(i))) continue;
            if (who) return true;
            for (int k = 0; k < words.size(); k++) {
                if (k != i && has(WHO, words.get(k))) return true;
            }
        }
        return false;
    }

    /** An exported symbol has no class, so either kind of word will do, and so will "game" and "local". */
    static boolean isKeySymbol(String symbol) {
        if (LIBRARY.matcher(symbol).matches()) return false;
        boolean key = false;
        for (String word : words(symbol)) {
            if (has(SKIP, word) || has(ASSET, word)) return false;
            key |= word.equals("game") || word.equals("local")
                    || !word.equals("fps") && (has(WHO, word) || has(WHAT, word));   // "fps" alone is the frame rate
        }
        return key;
    }

    /** The key_offsets.txt section for a name. An enemy's gun is the enemy's, and recoil is about aim. */
    private static String group(String name) {
        List<String> words = words(name);
        return any(ENEMY, words) ? "Enemy" : any(AIM, words) ? "Aim" : any(GUN, words) ? "Weapon"
                : any(PLAYER, words) ? "Player" : "Other";
    }

    /** Offsets only writes straight out; Key offsets holds each line back for its section. */
    private static void emit(PrintWriter out, Map<String, List<String>> groups, String name, String line) {
        if (groups == null) out.println(line);
        else groups.computeIfAbsent(group(name), k -> new ArrayList<>()).add(line);
    }

    /** Unity's, .NET's and the big SDKs' own code, which a key list is never after. */
    private static boolean isEngine(String image) {
        for (String prefix : new String[] {"mscorlib", "netstandard", "System", "Mono.", "Microsoft.", "UnityEngine",
                "Unity.", "Google", "Firebase", "Facebook", "Newtonsoft"}) {
            if (image.startsWith(prefix)) return true;
        }
        return false;
    }

    // ---- exported symbols ----

    private static void exports(Dumper.Target t, Dumper.Module m, PrintWriter out, Map<String, List<String>> groups) {
        long bias = m.base - m.minVaddr;
        Map<Long, Long> dynamic = Dumper.dynamic(t, bias, m.dynVaddr, m.dynSize);
        Long symtab = dynamic.get(6L), strtab = dynamic.get(5L), strsz = dynamic.get(10L);
        int count = symbolCount(t, bias, dynamic);
        if (symtab == null || strtab == null || strsz == null || strsz <= 0 || strsz > 1 << 26
                || count <= 0 || count > 1 << 22) return;
        ByteBuffer symbols = block(t, Dumper.pointer(bias, symtab), count * 24);
        byte[] names = block(t, Dumper.pointer(bias, strtab), strsz.intValue()).array();
        List<String> own = new ArrayList<>(), rest = new ArrayList<>();
        for (int o = 0; o < count * 24; o += 24) {
            int name = symbols.getInt(o), type = symbols.get(o + 4) & 0xf;
            long value = symbols.getLong(o + 8);
            // Only the functions (2) and variables (1) this library defines itself.
            if ((type != 1 && type != 2) || symbols.getShort(o + 6) == 0 || value == 0
                    || name <= 0 || name >= names.length) continue;
            String symbol = text(names, name);
            String line = "0x" + Long.toHexString(value) + " " + symbol;
            if (groups != null) {
                if (isKeySymbol(symbol)) emit(out, groups, symbol, line);
                continue;
            }
            // C++ names and g_ globals that no known library owns are the game's. Plain C names could be either.
            boolean games = (symbol.startsWith("_Z") || symbol.startsWith("g_")) && !LIBRARY.matcher(symbol).matches();
            (games ? own : rest).add(line);
        }
        section(out, m.name + " exports" + (own.isEmpty() ? "" : ": game"), own);
        section(out, m.name + " exports" + (own.isEmpty() ? "" : ": libraries and plain C names"), rest);
    }

    private static void section(PrintWriter out, String title, List<String> lines) {
        if (lines.isEmpty()) return;
        out.println("\n[" + title + "]");
        for (String line : lines) out.println(line);
    }

    /** How many symbols the table has, which only its hash table records. */
    private static int symbolCount(Dumper.Target t, long bias, Map<Long, Long> dynamic) {
        Long hash = dynamic.get(4L), gnu = dynamic.get(0x6ffffef5L);
        if (hash != null) return u32(t, Dumper.pointer(bias, hash) + 4);
        if (gnu == null) return 0;
        long at = Dumper.pointer(bias, gnu);
        int buckets = u32(t, at), first = u32(t, at + 4), bloom = u32(t, at + 8);
        if (buckets <= 0 || buckets > 1 << 22 || bloom < 0 || bloom > 1 << 22) return 0;
        long table = at + 16 + bloom * 8L, chain = table + buckets * 4L;
        ByteBuffer b = block(t, table, buckets * 4);
        int last = 0;
        for (int i = 0; i < buckets; i++) last = Math.max(last, b.getInt(i * 4));
        if (last < first) return first;
        while ((u32(t, chain + (last - first) * 4L) & 1) == 0 && last < 1 << 22) last++;   // bit 0 ends a chain
        return last + 1;
    }

    // ---- Unity IL2CPP ----

    private static void unity(Dumper.Target t, Dumper.Module m, File dir, List<String> apks, PrintWriter out,
            Map<String, List<String>> groups) throws IOException {
        Meta meta = null;
        if (Dumper.fromApks(apks, dir, false)) meta = parse(dir);
        if (meta == null) {
            Dumper.metadata(t, dir, Collections.<String>emptyList(), new StringBuilder());
            meta = parse(dir);
        }
        for (File copy : metadataFiles(dir)) copy.delete();   // only offsets.txt stays
        if (meta == null) {
            Dumper.say("Unity metadata is encrypted or too new or old: exports only");
            return;
        }
        try {
            classes(t, m, meta, find(t, m, meta), out, groups);
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {   // a layout this does not know
            Dumper.say("Unity metadata did not parse fully, offsets.txt is incomplete");
        }
    }

    private static File[] metadataFiles(File dir) {
        File[] files = dir.listFiles((d, name) -> name.startsWith("global-metadata"));
        return files == null ? new File[0] : files;
    }

    private static Meta parse(File dir) throws IOException {
        for (File f : metadataFiles(dir)) {
            try {
                return new Meta(Files.readAllBytes(f.toPath()));
            } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
                // a stray copy or a version this cannot read: try the next
            }
        }
        return null;
    }

    /** The parts of global-metadata.dat that name fields and methods. Throws if the file is not usable. */
    static final class Meta {
        private final ByteBuffer b;
        private final int version, strings;
        final int[] methods, fields, nested, types, images;   // {offset, record size, record count}
        private final int[] parent;

        Meta(byte[] data) {
            b = le(data);
            version = b.getInt(4);
            if (b.getInt(0) != 0xFAB11BAF
                    || !(version == 27 || version == 29 || version == 31 || version == 38 || version == 39)) {
                throw new IllegalArgumentException("unsupported metadata");
            }
            strings = b.getInt(8 + 2 * (version >= 38 ? 12 : 8));
            methods = table(5, version >= 31 ? 36 : 32, 20, 36);
            fields = table(11, 12, 9, 12);
            nested = table(15, 4, 1, 4);
            types = table(19, 88, 68, 88);
            images = table(20, 40, 34, 40);
            if (types[2] == 0 || images[2] == 0) throw new IllegalArgumentException("empty metadata");
            parent = new int[types[2]];
            Arrays.fill(parent, -1);
            for (int i = 0; i < types[2]; i++) {
                int end = record(types, i) + types[1];
                int start = b.getInt(end - 40), count = b.getShort(end - 16) & 0xffff;
                for (int k = 0; k < count; k++) {
                    int child = index(record(nested, start + k), nested[1]);
                    if (child >= 0 && child < types[2] && child != i) parent[child] = i;
                }
            }
        }

        /** Header section i. v38+ stores a record count, which also gives the record size. */
        private int[] table(int i, int fixed, int smallest, int largest) {
            boolean counted = version >= 38;
            int p = 8 + i * (counted ? 12 : 8);
            int offset = b.getInt(p), bytes = b.getInt(p + 4);
            int count = counted ? b.getInt(p + 8) : bytes / fixed;
            int size = counted && count > 0 ? bytes / count : fixed;
            if (offset < 0 || bytes < 0 || offset + (long) bytes > b.limit() || count < 0
                    || size < smallest || size > largest || (long) count * size > bytes) {
                throw new IllegalArgumentException("bad metadata");
            }
            return new int[] {offset, size, count};
        }

        int record(int[] table, int i) {
            if (i < 0 || i >= table[2]) throw new IllegalArgumentException("bad metadata index");
            return table[0] + i * table[1];
        }

        /** An index 1, 2 or 4 bytes wide. All ones means none. */
        int index(int at, int width) {
            if (width == 4) return b.getInt(at);
            int v = width == 2 ? b.getShort(at) & 0xffff : b.get(at) & 0xff;
            return v == (width == 2 ? 0xffff : 0xff) ? -1 : v;
        }

        String string(int index) {
            byte[] data = b.array();
            int from = strings + index;
            if (index < 0 || from < 0 || from >= data.length) throw new IllegalArgumentException("bad name");
            return text(data, from);
        }

        String name(int[] table, int i) {
            return string(b.getInt(record(table, i)));
        }

        /** Namespace.Outer.Inner */
        String fullName(int type) {
            String name = name(types, type);
            for (int depth = 0; parent[type] >= 0 && depth < 8; depth++) {
                type = parent[type];
                name = name(types, type) + "." + name;
            }
            String space = string(b.getInt(record(types, type) + 4));
            return space.isEmpty() ? name : space + "." + name;
        }
    }

    /** Where the library keeps its tables. Zero means not found. */
    private static final class Tables {
        final long[] code;   // per image: the array of method pointers
        final int[] codeSize;
        long registration;   // Il2CppMetadataRegistration.fieldOffsetsCount

        Tables(int images) {
            code = new long[images];
            codeSize = new int[images];
        }
    }

    private static final int STEP = 1 << 20, OVERLAP = 256;

    private interface Chunk {
        void scan(long addr, byte[] buf, int len);
    }

    private static void read(Dumper.Target t, Dumper.Module m, Chunk chunk) throws IOException {
        byte[] buf = new byte[STEP + OVERLAP];
        for (long done = 0; done < m.size; done += STEP) {
            int n = (int) Math.min(buf.length, m.size - done);
            Dumper.pace(n);
            if (t.read(m.base + done, buf, n) == n && !t.alive()) throw new IOException("the game closed during the dump");
            chunk.scan(m.base + done, buf, n);
            Dumper.advance(Math.min(STEP, m.size - done));
        }
    }

    private static Tables find(Dumper.Target t, Dumper.Module m, Meta meta) throws IOException {
        int images = meta.images[2];
        byte[][] wanted = new byte[images][];
        for (int i = 0; i < images; i++) wanted[i] = meta.name(meta.images, i).getBytes(StandardCharsets.UTF_8);
        int[] methods = new int[images];
        TreeMap<Integer, Integer> starts = imageStarts(meta);
        for (int i = 0; i < meta.types[2]; i++) {
            Map.Entry<Integer, Integer> image = starts.floorEntry(i);
            if (image != null) methods[image.getValue()] += methodCount(meta, i);
        }

        Dumper.say("Looking for Unity's tables in " + m.name);
        Dumper.expect(m.size * 2);
        Map<Long, Integer> nameAt = new HashMap<>();   // where each image's "Name.dll" text sits
        read(t, m, (addr, buf, n) -> {
            for (int end = 4; end < n; end++) {
                if (buf[end] != 0 || buf[end - 1] != 'l' || buf[end - 2] != 'l' || buf[end - 3] != 'd'
                        || buf[end - 4] != '.') continue;
                for (int i = 0; i < wanted.length; i++) {
                    if (endsAt(buf, end, wanted[i])) nameAt.put(addr + end - wanted[i].length, i);
                }
            }
        });

        Tables tables = new Tables(images);
        long typeCount = meta.types[2];
        read(t, m, (addr, buf, n) -> {
            ByteBuffer b = le(buf);
            for (int o = 0; o < STEP && o + 8 <= n; o += 8) {
                long v = b.getLong(o), at = addr + o;
                Integer image = inside(m, v) ? nameAt.get(v) : null;
                if (image != null) {   // Il2CppCodeGenModule: name, method count, method pointers
                    long count = u64(t, at + 8), pointers = u64(t, at + 16);
                    if (count > 0 && count <= methods[image] && inside(m, pointers)) {
                        tables.code[image] = pointers;
                        tables.codeSize[image] = (int) count;
                    }
                } else if (v == typeCount && tables.registration == 0 && u64(t, at + 16) == typeCount
                        && inside(m, u64(t, at - 24)) && inside(m, u64(t, at + 8)) && inside(m, u64(t, at + 24))) {
                    tables.registration = at;
                }
            }
        });
        return tables;
    }

    /** The first type of each image, to tell which image a type belongs to. */
    private static TreeMap<Integer, Integer> imageStarts(Meta meta) {
        TreeMap<Integer, Integer> starts = new TreeMap<>();
        int width = 4 - (40 - meta.images[1]) / 2;
        for (int i = 0; i < meta.images[2]; i++) starts.put(meta.index(meta.record(meta.images, i) + 8, width), i);
        return starts;
    }

    private static int methodCount(Meta meta, int type) {
        return meta.b.getShort(meta.record(meta.types, type) + meta.types[1] - 24) & 0xffff;
    }

    private static void classes(Dumper.Target t, Dumper.Module m, Meta meta, Tables tables, PrintWriter out,
            Map<String, List<String>> groups) {
        boolean keyOnly = groups != null;
        long fieldTable = 0, typeTable = 0, typeTableSize = 0;
        if (tables.registration != 0) {
            fieldTable = u64(t, tables.registration + 8);
            typeTable = u64(t, tables.registration - 24);
            typeTableSize = u64(t, tables.registration - 32);
        }
        int count = meta.types[2];
        ByteBuffer fieldsOf = block(t, fieldTable, fieldTable == 0 ? 0 : count * 8);
        ByteBuffer typeAt = block(t, typeTable, typeTableSize > 0 && typeTableSize < 1 << 22 ? (int) typeTableSize * 8 : 0);
        ByteBuffer[] code = new ByteBuffer[meta.images[2]];
        for (int i = 0; i < code.length; i++) code[i] = block(t, tables.code[i], tables.codeSize[i] * 8);
        TreeMap<Integer, Integer> starts = imageStarts(meta);
        long bias = m.base - m.minVaddr;
        int fields = 0, methods = 0;
        if (!keyOnly) out.println("\n[" + m.name + " classes]");
        boolean[] skipped = new boolean[meta.images[2]];
        for (int i = 0; keyOnly && i < skipped.length; i++) skipped[i] = isEngine(meta.name(meta.images, i));
        for (int i = 0; i < count; i++) {
            Map.Entry<Integer, Integer> image = starts.floorEntry(i);
            if (image != null && skipped[image.getValue()]) continue;
            int end = meta.record(meta.types, i) + meta.types[1];
            int fieldStart = meta.b.getInt(end - 56), methodStart = meta.b.getInt(end - 52);
            int methodCount = methodCount(meta, i), fieldCount = meta.b.getShort(end - 20) & 0xffff;
            boolean valueType = (meta.b.getInt(end - 8) & 1) != 0;
            String type = meta.fullName(i);
            String simple = meta.name(meta.types, i);

            long offsetsAt = fieldsOf.capacity() == 0 ? 0 : fieldsOf.getLong(i * 8);
            if (fieldCount > 0 && inside(m, offsetsAt)) {
                ByteBuffer offsets = block(t, offsetsAt, fieldCount * 4);
                for (int k = 0; k < fieldCount; k++) {
                    int record = meta.record(meta.fields, fieldStart + k);
                    int attrs = attributes(t, typeAt, meta.index(record + 4, meta.fields[1] - 8));
                    int offset = offsets.getInt(k * 4);
                    if ((attrs & 0x40) != 0 || offset < 0) continue;   // a const has no storage, -1 is thread static
                    String field = meta.name(meta.fields, fieldStart + k);
                    if (keyOnly && !isKey(simple, field, false)) continue;
                    boolean isStatic = (attrs & 0x10) != 0;
                    if (valueType && !isStatic && offset >= 16) offset -= 16;   // the boxed object's header
                    int index = meta.index(record + 4, meta.fields[1] - 8);
                    String kind = index < 0 || index >= typeAt.capacity() / 8 ? ""
                            : typeName(t, meta, typeAt.getLong(index * 8), 0);
                    emit(out, groups, type + "." + field, "0x" + Integer.toHexString(offset) + " " + type + "." + field
                            + (isStatic ? " static" : "") + (kind.isEmpty() ? "" : " : " + kind));
                    fields++;
                }
            }

            if (image == null) continue;
            ByteBuffer pointers = code[image.getValue()];
            for (int k = 0; k < methodCount; k++) {
                int record = meta.record(meta.methods, methodStart + k);
                int row = meta.b.getInt(record + meta.methods[1] - 12) & 0xffffff;   // from its token
                if (row < 1 || row * 8 > pointers.capacity()) continue;
                long pointer = pointers.getLong((row - 1) * 8);
                if (!inside(m, pointer)) continue;   // abstract and unused generic methods have none
                String method = meta.name(meta.methods, methodStart + k);
                if (keyOnly && !isKey(simple, method, true)) continue;
                emit(out, groups, type + "." + method, "0x" + Long.toHexString(pointer - bias) + " " + type + "." + method + "()");
                methods++;
            }
        }
        Dumper.say("Unity offsets: " + methods + " methods, " + fields + " fields");
        boolean anyCode = false;
        for (long at : tables.code) anyCode |= at != 0;
        if (!anyCode) Dumper.say("Method tables not found, the game may protect them");
        if (tables.registration == 0) Dumper.say("Field table not found, the game may protect it");
        if (keyOnly && methods + fields == 0) Dumper.say("No key names found, try Offsets only");
    }

    /** The attribute bits of an Il2CppType: static, const and so on. */
    private static int attributes(Dumper.Target t, ByteBuffer typeAt, int index) {
        if (index < 0 || index >= typeAt.capacity() / 8) return 0;
        int bits = u32(t, typeAt.getLong(index * 8) + 8);
        return bits == -1 ? 0 : bits & 0xffff;
    }

    /** What an Il2CppType holds, such as float or Vector3[]. Empty if it cannot be told. */
    private static String typeName(Dumper.Target t, Meta meta, long type, int depth) {
        long data = u64(t, type);
        int bits = u32(t, type + 8), kind = bits == -1 || depth > 4 ? 0 : bits >> 16 & 0xff;
        if (kind >= 2 && kind < 2 + PLAIN.length) return PLAIN[kind - 2];
        switch (kind) {
            case 0x0f: return typeName(t, meta, data, depth + 1) + "*";
            case 0x11:
            case 0x12: return className(t, meta, data);
            case 0x13:
            case 0x1e: return "T";
            case 0x14: return typeName(t, meta, u64(t, data), depth + 1) + "[,]";
            case 0x15: {   // Il2CppGenericClass: the open type, then the list of arguments
                String open = typeName(t, meta, u64(t, data), depth + 1);
                long list = u64(t, data + 8);
                int n = u32(t, list);
                if (open.isEmpty() || n < 1 || n > 8) return open;
                StringBuilder name = new StringBuilder(open).append('<');
                long args = u64(t, list + 8);
                for (int i = 0; i < n; i++) {
                    name.append(i == 0 ? "" : ", ").append(typeName(t, meta, u64(t, args + i * 8L), depth + 1));
                }
                return name.append('>').toString();
            }
            case 0x18: return "IntPtr";
            case 0x19: return "UIntPtr";
            case 0x1c: return "object";
            case 0x1d: return typeName(t, meta, data, depth + 1) + "[]";
            default: return "";
        }
    }

    /** A class's own name. data is its index, or once the game has loaded it, a pointer to its definition. */
    private static String className(Dumper.Target t, Meta meta, long data) {
        try {
            String name = data >= 0 && data < meta.types[2] ? meta.name(meta.types, (int) data)
                    : meta.string(u32(t, data));   // a definition starts with its name
            int tick = name.indexOf('`');   // List`1
            return tick < 0 ? name : name.substring(0, tick);
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            return "";
        }
    }

    // ---- small helpers ----

    private static boolean inside(Dumper.Module m, long address) {
        return address >= m.base && address < m.base + m.size;
    }

    private static boolean endsAt(byte[] buf, int end, byte[] word) {
        int from = end - word.length;
        if (from < 0) return false;
        for (int i = 0; i < word.length; i++) if (buf[from + i] != word[i]) return false;
        return true;
    }

    /** A NUL-terminated name. It comes from the game, so line breaks are taken out. */
    private static String text(byte[] data, int from) {
        int end = from;
        while (end < data.length && data[end] != 0) end++;
        return CONTROL.matcher(new String(data, from, end - from, StandardCharsets.UTF_8)).replaceAll("_");
    }

    private static ByteBuffer le(byte[] b) {
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
    }

    /** A copy of game memory. Unreadable parts are zero. */
    private static ByteBuffer block(Dumper.Target t, long addr, int len) {
        byte[] b = new byte[len];
        if (len > 0) t.read(addr, b, len);
        return le(b);
    }

    /** -1 if it cannot be read. */
    private static int u32(Dumper.Target t, long addr) {
        byte[] b = new byte[4];
        return t.read(addr, b, 4) == 0 ? le(b).getInt() : -1;
    }

    private static long u64(Dumper.Target t, long addr) {
        byte[] b = new byte[8];
        return t.read(addr, b, 8) == 0 ? le(b).getLong() : -1;
    }
}
