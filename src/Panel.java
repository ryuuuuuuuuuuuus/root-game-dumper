import android.graphics.*;
import android.hardware.display.DisplayManagerGlobal;
import android.os.*;
import android.view.*;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.Process;   // not android.os.Process
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

/**
 * Floating dumper panel drawn straight to SurfaceFlinger, run by app_process as root.
 * No window and no app: WindowManager refuses app_process on recent Android.
 */
public class Panel {
    static final int HEAD = 40, PAD = 8;   // dp
    static final int SIZE = 75;             // percent of normal size, PANEL_SIZE=90 sh panel.sh changes it
    static final int BG = 0xFF161719, EDGE = 0x1FFFFFFF, RULE = 0x14FFFFFF, KEY = 0x12FFFFFF,
            TRACK = 0xFF34363C, KNOB = 0xFFC2C5CC, TEXT = 0xFFECEDEF, MUTED = 0xFF7D8088,
            ICON = 0xFFA7AAB1, ACCENT = 0xFF5BD68A, DARK = 0xFF161719, DANGER = 0xFFF0706A;

    /** What the panel needs from the phone. A test on a computer stands in for it. */
    interface Screen {
        int width();        // logical display, px
        int height();
        float density();    // px per dp
        Layer layer(int width, int height);
        void pilfer();      // the app underneath stops receiving the current touch
        void exit();
    }

    interface Layer {
        Canvas lock();
        void post(Canvas c);
        void place(float x, float y, int z, boolean visible);
    }

    /** One line of a window. Lines are rebuilt on every draw, so taps match what is on screen. */
    abstract static class Item {
        final int h;             // dp
        final String[] texts;    // what it says, left to right

        Item(int h, String... texts) {
            this.h = h;
            this.texts = texts;
        }

        abstract void draw(Canvas c, int width);

        /** What a tap at x does, or null for nothing. */
        Runnable tap(float x, int width) {
            return null;
        }
    }

    static final class Win {
        final String title;
        final int width;         // dp
        final boolean closable;
        final Layer layer;
        final Runnable body;     // fills items
        final List<Item> items = new ArrayList<>();
        float x, y;              // px
        float scroll;            // dp
        int content;             // dp, height of all items
        boolean open, mini;

        Win(String title, int width, boolean closable, Layer layer, Runnable body) {
            this.title = title;
            this.width = width;
            this.closable = closable;
            this.layer = layer;
            this.body = body;
        }
    }

    private static final class Btn {
        final String label;
        final int color, fill;
        final Runnable run;

        Btn(String label, int color, int fill, Runnable run) {
            this.label = label;
            this.color = color;
            this.fill = fill;
            this.run = run;
        }
    }

    /** One running Dumper process. */
    static final class Job {
        private Process process;
        private boolean cancelled;

        synchronized void started(Process p) {
            process = p;
            if (cancelled) p.destroy();
        }

        synchronized void cancel() {
            cancelled = true;
            if (process != null) process.destroy();
        }
    }

    // Replaced by the test.
    String[] dumper = {"/system/bin/app_process", "/system/bin", "--nice-name=rootdumper", "Dumper"};
    String[] packageManager = {"pm"};
    String out = "/sdcard/Download/Dumps";

    private final Screen screen;
    private final Handler ui;
    private final float d;                                   // px per dp
    private final int maxHeight;                             // dp, fits the screen both ways up
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final Typeface regular = Typeface.create("sans-serif", Typeface.NORMAL);
    final Win menu, games, dump, files, log;
    final List<Win> order = new ArrayList<>();               // back to front
    private final Layer eye;
    float eyeRight, eyeY;                                    // px, from the right edge so it stays there
    boolean hidden;
    private int seenWidth, seenHeight;

    private final String[] labels;                           // your own on/off buttons
    final boolean[] on;

    String game, engine;                                     // the picked process
    List<String[]> running;                                  // {process, pid, engine}
    private String gamesNote = "";
    private List<String[]> libs;                             // {name, base, bytes}
    private long memory = -1;
    Job job;
    private Win jobWindow;
    String status = "";
    private boolean failed;
    private float progress;
    private List<String[]> dumps;                            // {path under out, bytes}
    private String expanded;                                 // the file whose buttons are showing
    private String armed;                                    // the button waiting for its second tap
    final List<String> lines = new ArrayList<>();
    private boolean redrawPending;

    Panel(Screen screen, Handler ui, String[] labels) {
        this.screen = screen;
        this.ui = ui;
        this.labels = labels;
        on = new boolean[labels.length];
        d = screen.density();
        seenWidth = screen.width();
        seenHeight = screen.height();
        maxHeight = Math.min(360, (int) (Math.min(seenWidth, seenHeight) / d) - 24);
        paint.setStrokeCap(Paint.Cap.ROUND);
        menu = window("Panel", 200, false, this::menuBody);
        games = window("Games", 280, true, this::gamesBody);
        dump = window("Dump", 280, true, this::dumpBody);
        files = window("Files", 280, true, this::filesBody);
        log = window("Log", 280, true, this::logBody);
        order.addAll(Arrays.asList(games, dump, files, log, menu));
        boolean wide = seenWidth > seenHeight;
        menu.x = 12 * d;
        menu.y = 72 * d;
        Win[] sections = {games, dump, files, log};
        for (int i = 0; i < sections.length; i++) {
            sections[i].x = ((wide ? 220 : 24) + 16 * i) * d;
            sections[i].y = ((wide ? 24 : 360 + 40 * labels.length) + 24 * i) * d;
        }
        eye = screen.layer(px(44), px(44));
        eyeRight = 12 * d;
        eyeY = 72 * d;
        menu.open = true;
        draw(menu);
        drawEye();
    }

    private Win window(String title, int width, boolean closable, Runnable body) {
        return new Win(title, width, closable, screen.layer(px(width), px(maxHeight)), body);
    }

    private int px(float dp) {
        return Math.round(dp * d);
    }

    /** PANEL_SIZE as typed by the user, kept between 50 and 150. */
    static int percent(String s) {
        try {
            return Math.max(50, Math.min(150, Integer.parseInt(s.trim())));
        } catch (RuntimeException e) {   // not set, or not a number
            return SIZE;
        }
    }

    private static float clamp(float v, float low, float high) {
        return Math.max(low, Math.min(v, high));
    }

    // ---- the windows ----

    private void menuBody() {
        note(menu, game == null ? "No game selected" : game, game == null ? MUTED : ICON);
        for (int i = 0; i < labels.length; i++) toggle(menu, i);
        for (Win w : new Win[]{games, dump, files, log}) menuRow(w.title, TEXT, w.open, () -> openSection(w));
        boolean sure = "stop".equals(armed);
        menuRow(sure ? "Tap again to stop" : "Stop panel", DANGER, false, twice("stop", this::stop));
    }

    private void gamesBody() {
        buttons(games, button("Refresh", this::scan));
        if (!gamesNote.isEmpty()) paragraph(games, gamesNote, MUTED);
        if (running == null) return;
        for (String[] r : running) row(games, r[0], "pid " + r[1], r[2], ACCENT, -1, () -> select(r[0], r[2]));
    }

    private void dumpBody() {
        if (game == null) {
            note(dump, "Pick a game first", MUTED);
            buttons(dump, button("Pick a game", () -> openSection(games)));
            return;
        }
        row(dump, game, engine, "", MUTED, -1, null);
        buttons(dump, primary("Auto dump", () -> dumpFiles("auto", "Auto dump")));
        buttons(dump, button("Libraries", this::listLibs),
                button("Unity metadata", () -> dumpFiles("meta", "Unity metadata")));
        buttons(dump, button("Memory", this::measure), button("Memory map", () -> {
            String process = game;
            start(dump, "Memory map", () -> args("maps", process, out), this::afterDump);
        }));
        buttons(dump, button("Offsets only", () -> dumpFiles("offsets", "Offsets only")),
                button("Key offsets", () -> dumpFiles("keyoffsets", "Key offsets")));
        buttons(dump, button("Copy APK files", () -> dumpFiles("apk", "Copy APK files")));
        jobStatus(dump);
        if (memory >= 0) {
            note(dump, "Readable memory: " + Dumper.mb(memory), ICON);
            buttons(dump, button("Dump memory now", this::dumpMemory));
        }
        if (libs == null) return;
        note(dump, libs.isEmpty() ? "No libraries found" : "Tap a library to dump it", MUTED);
        if (libs.isEmpty()) return;
        buttons(dump, button("Dump all " + libs.size(), () -> dumpLib("all")));
        long biggest = 1;
        for (String[] lib : libs) biggest = Math.max(biggest, Long.parseLong(lib[2]));
        for (String[] lib : libs) {
            long size = Long.parseLong(lib[2]);
            row(dump, lib[0], "0x" + lib[1], Dumper.mb(size), MUTED, (float) size / biggest, () -> dumpLib(lib[1]));
        }
    }

    private void filesBody() {
        if (game == null) {
            note(files, "Pick a game to see its dumps", MUTED);
            return;
        }
        buttons(files, button("Refresh", this::listFiles), button("Compare dumps", () -> {
            String process = game;
            start(files, "Compare dumps", () -> args("compare", out, process), this::listFiles);
        }));
        String folder = Dumper.safe(game);
        paragraph(files, out + "/" + folder, MUTED);
        if (jobWindow == files) jobStatus(files);
        if (dumps == null) {
            note(files, "Loading", MUTED);
            return;
        }
        if (dumps.isEmpty()) {
            note(files, "No dumps yet", MUTED);
            return;
        }
        String group = "";
        for (String[] r : dumps) {
            String rel = r[0], shown = rel.startsWith(folder + "/") ? rel.substring(folder.length() + 1) : rel;
            int slash = shown.indexOf('/');
            String of = slash < 0 ? "" : shown.substring(0, slash);
            if (!of.equals(group)) {   // one heading per dump, 20261228-134019 shown as date and time
                group = of;
                note(files, of.replaceFirst("(\\d{4})(\\d\\d)(\\d\\d)-(\\d\\d)(\\d\\d)(\\d\\d)", "$1-$2-$3 $4:$5:$6"), MUTED);
            }
            row(files, shown.substring(slash + 1), "", Dumper.mb(Long.parseLong(r[1])), MUTED, -1,
                    () -> expanded = rel.equals(expanded) ? null : rel);
            if (!rel.equals(expanded)) continue;
            Btn delete = confirm("delete " + rel, "Delete", "Tap again", () -> delete(rel));
            if (rel.endsWith("/")) {
                buttons(files, delete);
            } else {
                buttons(files, button("Extract strings",
                        () -> start(files, "Extract strings", () -> args("strings", out, rel), this::listFiles)), delete);
            }
        }
        buttons(files, confirm("delete all", "Delete all dumps of this game", "Tap again to delete all",
                () -> delete(folder)));
    }

    private void logBody() {
        if (lines.isEmpty()) note(log, "Nothing yet", MUTED);
        for (int i = lines.size() - 1; i >= 0; i--) {   // newest first
            for (String part : wrap(lines.get(i), log.width - 32, 11, Typeface.MONOSPACE)) mono(log, part, ICON);
        }
    }

    private void jobStatus(Win w) {
        if (job != null) bar(w, progress);
        if (!status.isEmpty()) paragraph(w, status, failed ? DANGER : ICON);
        if (job != null) buttons(w, button("Cancel", this::cancel));
    }

    // ---- what the buttons do ----

    void openSection(Win w) {
        if (!w.open) w.scroll = 0;
        w.open = true;
        w.mini = false;
        if (w == games && running == null) scan();
        if (w == files) listFiles();
        draw(w);             // its height is needed to place it
        besideMenu(w);
        keepOnScreen(w);
        front(w);
        refresh();
    }

    private void close(Win w) {
        w.open = false;
        place(w);
        refresh();
    }

    private void scan() {
        gamesNote = "Scanning";
        List<String[]> found = new ArrayList<>();
        query(() -> {
            List<String> a = args("list");
            for (String line : pm("list", "packages", "-3")) {
                if (line.startsWith("package:")) a.add(line.substring(8).trim());
            }
            if (a.size() == 1) throw new IOException("Could not list installed apps");
            return a;
        }, found::add, error -> {
            if (error != null) {
                gamesNote = error;
                return;
            }
            found.sort((a, b) -> a[0].compareTo(b[0]));
            running = found;
            gamesNote = found.isEmpty() ? "No game is running. Open one, then Refresh" : found.size() + " running";
        });
    }

    private void select(String process, String kind) {
        game = process;
        engine = kind;
        libs = null;
        dumps = null;
        expanded = null;
        memory = -1;
        if (job == null) status = "";
        close(games);
        openSection(dump);
        if (files.open) listFiles();
    }

    private void listLibs() {
        String process = game;
        List<String[]> found = new ArrayList<>();
        query(() -> args("modules", process), found::add, error -> {
            if (!process.equals(game)) return;
            if (error == null) libs = found;
            else fail(error);
        });
    }

    private void measure() {
        String process = game;
        List<String[]> found = new ArrayList<>();
        query(() -> args("memsize", process), found::add, error -> {
            if (!process.equals(game)) return;
            if (error == null && !found.isEmpty()) memory = Long.parseLong(found.get(0)[0]);
            else fail(error);
        });
    }

    private void dumpMemory() {
        String process = game;
        memory = -1;
        start(dump, "Memory dump", () -> args("mem", process, out), this::afterDump);
    }

    private void dumpLib(String base) {
        String process = game;
        start(dump, "Library dump", () -> args("lib", process, out, base), this::afterDump);
    }

    /** auto, meta, offsets, keyoffsets and apk also read the game's APK files. */
    private void dumpFiles(String command, String title) {
        String process = game;
        start(dump, title, () -> {
            List<String> a = args(command, process, out);
            int colon = process.indexOf(':');
            for (String line : pm("path", colon < 0 ? process : process.substring(0, colon))) {
                if (line.startsWith("package:")) a.add(line.substring(8).trim());
            }
            return a;
        }, this::afterDump);
    }

    private void afterDump() {
        if (files.open) listFiles();
    }

    private void listFiles() {
        if (game == null) return;
        String process = game;
        List<String[]> found = new ArrayList<>();
        query(() -> args("files", out, process), found::add, error -> {
            if (!process.equals(game)) return;
            dumps = found;
            if (error != null) fail(error);
        });
    }

    private void delete(String rel) {
        expanded = null;
        start(files, "Delete", () -> args("delete", out, rel), this::listFiles);
    }

    private void cancel() {
        if (job == null) return;
        job.cancel();
        job = null;
        failed = false;
        status = "Cancelled. Files saved so far stay in the dump folder";
        log(status);
    }

    private void stop() {
        if (job != null) job.cancel();
        screen.exit();
    }

    /** Destructive actions need a second tap within 3 seconds. */
    private Runnable twice(String id, Runnable go) {
        return () -> {
            if (id.equals(armed)) {
                armed = null;
                go.run();
                return;
            }
            armed = id;
            ui.postDelayed(() -> {
                if (id.equals(armed)) {
                    armed = null;
                    refresh();
                }
            }, 3000);
        };
    }

    // ---- running Dumper ----

    private static List<String> args(String... a) {
        return new ArrayList<>(Arrays.asList(a));
    }

    private static BufferedReader reader(Process p) {
        return new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
    }

    private List<String> pm(String... a) throws IOException, InterruptedException {
        List<String> command = args(packageManager);
        command.addAll(Arrays.asList(a));
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        List<String> out = new ArrayList<>();
        try (BufferedReader r = reader(p)) {
            for (String line; (line = r.readLine()) != null; ) out.add(line);
        }
        p.waitFor();
        return out;
    }

    /** Rows and text lines arrive on the UI thread, then done gets null or the error. */
    private void exec(Callable<List<String>> arguments, Job j, Consumer<String[]> onRow,
                      Consumer<String> onLine, Consumer<String> done) {
        new Thread(() -> {
            String error = null;
            try {
                List<String> command = args(dumper);
                command.addAll(arguments.call());
                Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
                j.started(p);
                try (BufferedReader r = reader(p)) {
                    for (String line; (line = r.readLine()) != null; ) {
                        String text = line;
                        if (line.startsWith("@e ")) error = line.substring(3);
                        else if (line.startsWith("@d\t")) ui.post(() -> onRow.accept(text.substring(3).split("\t")));
                        else ui.post(() -> onLine.accept(text));
                    }
                }
                if (p.waitFor() != 0 && error == null) error = "The dumper stopped early, see Log";
            } catch (Exception e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            String result = error;
            ui.post(() -> {
                done.accept(result);
                refresh();
            });
        }).start();
    }

    /** A quick read that may run beside a dump. */
    private void query(Callable<List<String>> arguments, Consumer<String[]> onRow, Consumer<String> done) {
        exec(arguments, new Job(), onRow, this::log, done);
    }

    /** A dump or delete: one at a time, with progress and Cancel. */
    private void start(Win from, String title, Callable<List<String>> arguments, Runnable after) {
        if (job != null) {
            log("Wait for the current job, or cancel it");
            return;
        }
        Job j = new Job();
        job = j;
        jobWindow = from;
        status = title;
        failed = false;
        progress = 0;
        log(title + " started");
        exec(arguments, j, row -> { }, line -> {
            if (job == j) jobLine(line);
        }, error -> {
            if (job != j) return;        // cancelled
            job = null;
            if (error != null) fail(error);
            after.run();
        });
    }

    private void jobLine(String line) {
        String[] n = line.split(" ");
        if (n.length == 3 && n[0].equals("@p")) {
            long done = Long.parseLong(n[1]), total = Long.parseLong(n[2]);
            progress = total > 0 ? (float) done / total : 0;
            status = Dumper.mb(done) + " of " + Dumper.mb(total);
        } else {
            status = line;
            log(line);
        }
        refresh();
    }

    private void fail(String error) {
        failed = true;
        status = String.valueOf(error);
        log("Error: " + status);
    }

    private void log(String line) {
        lines.add(line);
        if (lines.size() > 100) lines.remove(0);
        System.out.println(line);
        refresh();
    }

    // ---- touch and placement ----

    private boolean holding, moved, onEye;
    private Win held;
    private float downX, downY, startX, startY, startScroll;

    // shortcut: only the first finger is read, so the panel ignores a second finger
    // while another one is down (games); read all pointers if that matters.
    void touch(int action, float x, float y) {
        if (action == 0) {                       // down
            relayout();
            onEye = x >= eyeX() && x < eyeX() + 44 * d && y >= eyeY && y < eyeY + 44 * d;
            held = onEye ? null : windowAt(x, y);
            holding = onEye || held != null;
            if (!holding) return;
            screen.pilfer();                     // the app underneath stops receiving this touch
            moved = false;
            downX = x;
            downY = y;
            startX = onEye ? eyeRight : held.x;
            startY = onEye ? eyeY : held.y;
            if (held != null) {
                startScroll = held.scroll;
                front(held);
            }
        } else if (!holding) {
            return;
        } else if (action == 2) {                // move
            if (Math.abs(x - downX) + Math.abs(y - downY) > 8 * d) moved = true;
            if (!moved) return;
            if (onEye) {
                eyeRight = startX - (x - downX);
                eyeY = startY + (y - downY);
                placeEye();
            } else if (downY - startY < HEAD * d) {      // started on the title: move
                held.x = startX + x - downX;
                held.y = startY + y - downY;
                keepOnScreen(held);
                place(held);
            } else if (!held.mini) {                     // started on the body: scroll
                held.scroll = startScroll - (y - downY) / d;
                draw(held);
            }
        } else if (action == 1) {                // up
            holding = false;
            if (moved) return;
            if (onEye) toggleHidden();
            else tap(held, (downX - startX) / d, (downY - startY) / d);   // where it was when touched
        } else if (action == 3) {                // cancel
            holding = false;
        }
    }

    private void tap(Win w, float px, float py) {       // dp from the window's corner
        if (py < HEAD) {
            if (w.closable && px >= w.width - 40) {
                close(w);
            } else if (px >= w.width - (w.closable ? 72 : 40)) {
                w.mini = !w.mini;
                draw(w);
            }
            return;
        }
        if (py >= HEAD + view(w)) return;                // the padding under the last line
        float y = py - HEAD + w.scroll, top = 0;
        for (Item item : w.items) {
            if (y >= top && y < top + item.h) {
                Runnable action = item.tap(px, w.width);
                if (action != null) {
                    action.run();
                    refresh();
                }
                return;
            }
            top += item.h;
        }
    }

    private Win windowAt(float x, float y) {
        if (hidden) return null;
        for (int i = order.size() - 1; i >= 0; i--) {
            Win w = order.get(i);
            if (w.open && x >= w.x && x < w.x + w.width * d && y >= w.y && y < w.y + height(w) * d) return w;
        }
        return null;
    }

    private void front(Win w) {
        order.remove(w);
        order.add(w);
        for (Win each : order) place(each);
    }

    private void place(Win w) {
        int z = Integer.MAX_VALUE - 10 + order.indexOf(w);      // the eye stays above all
        w.layer.place(w.x, w.y, z, w.open && !hidden);
    }

    private void toggleHidden() {
        hidden = !hidden;
        for (Win w : order) place(w);
        drawEye();
    }

    private void keepOnScreen(Win w) {
        w.x = clamp(w.x, 0, screen.width() - w.width * d);
        w.y = clamp(w.y, 0, screen.height() - height(w) * d);
    }

    /** Landscape has room to open a section next to the menu instead of on top of it. */
    private void besideMenu(Win w) {
        float right = menu.x + (menu.width + 8) * d;
        boolean overlaps = w.x < right && w.x + w.width * d > menu.x;
        if (w != menu && screen.width() > screen.height() && overlaps && right + w.width * d <= screen.width()) {
            w.x = right;
        }
    }

    private float eyeX() {
        return clamp(screen.width() - eyeRight - 44 * d, 0, screen.width() - 44 * d);
    }

    private void placeEye() {
        eyeRight = clamp(eyeRight, 0, screen.width() - 44 * d);
        eyeY = clamp(eyeY, 0, screen.height() - 44 * d);
        eye.place(eyeX(), eyeY, Integer.MAX_VALUE, true);
    }

    /** Keeps everything on screen after a rotation. */
    void relayout() {
        if (screen.width() == seenWidth && screen.height() == seenHeight) return;
        seenWidth = screen.width();
        seenHeight = screen.height();
        for (Win w : order) {
            if (w.open) {
                besideMenu(w);
                keepOnScreen(w);
            }
            place(w);
        }
        placeEye();
    }

    private void watchRotation() {
        relayout();
        ui.postDelayed(this::watchRotation, 700);
    }

    // ---- drawing ----

    private void refresh() {
        if (redrawPending) return;
        redrawPending = true;
        ui.post(() -> {
            redrawPending = false;
            for (Win w : order) if (w.open) draw(w);
        });
    }

    private int view(Win w) {
        return Math.min(w.content, maxHeight - HEAD - PAD);
    }

    int height(Win w) {
        return w.mini ? HEAD : HEAD + view(w) + PAD;
    }

    void draw(Win w) {
        w.items.clear();
        w.body.run();
        int content = 0;
        for (Item item : w.items) content += item.h;
        w.content = content;
        int view = view(w);
        w.scroll = clamp(w.scroll, 0, content - view);
        int h = height(w);

        Canvas c = w.layer.lock();
        c.drawColor(0, PorterDuff.Mode.CLEAR);
        c.scale(d, d);                           // everything below is in dp
        ink(BG, 0);
        c.drawRoundRect(0, 0, w.width, h, 16, 16, paint);
        ink(EDGE, 1);
        c.drawRoundRect(0.5f, 0.5f, w.width - 0.5f, h - 0.5f, 15.5f, 15.5f, paint);
        text(c, w.title, 16, 25, TEXT, 14, medium);
        if (w == menu) text(c, "root", 60, 25, MUTED, 11, Typeface.MONOSPACE);

        ink(ICON, 1.5f);
        float mini = w.closable ? w.width - 56 : w.width - 20;
        c.drawLine(mini - 5, 20, mini + 5, 20, paint);                             // minimise
        if (w.closable) {
            c.drawLine(w.width - 25, 15, w.width - 15, 25, paint);                 // close
            c.drawLine(w.width - 25, 25, w.width - 15, 15, paint);
        }
        if (!w.mini) {
            ink(RULE, 1);
            c.drawLine(1, HEAD, w.width - 1, HEAD, paint);
            c.save();
            c.clipRect(0, HEAD + 1, w.width, HEAD + view);
            c.translate(0, HEAD - w.scroll);
            float top = 0;
            for (Item item : w.items) {
                if (top + item.h > w.scroll && top < w.scroll + view) {
                    c.save();
                    c.translate(0, top);
                    item.draw(c, w.width);
                    c.restore();
                }
                top += item.h;
            }
            c.restore();
            if (content > view) {                // scroll position
                float thumb = (float) view * view / content;
                float at = HEAD + w.scroll * view / content;
                ink(TRACK, 0);
                c.drawRoundRect(w.width - 5, at + 2, w.width - 2, at + thumb - 2, 1.5f, 1.5f, paint);
            }
        }
        w.layer.post(c);
        keepOnScreen(w);
        place(w);
    }

    private void drawEye() {
        Canvas c = eye.lock();
        c.drawColor(0, PorterDuff.Mode.CLEAR);
        c.scale(d, d);
        ink(BG, 0);
        c.drawCircle(22, 22, 21, paint);
        ink(EDGE, 1);
        c.drawCircle(22, 22, 21, paint);
        ink(ICON, 1.5f);
        Path lid = new Path();
        lid.moveTo(12, 22);
        lid.quadTo(22, 11, 32, 22);
        lid.quadTo(22, 33, 12, 22);
        c.drawPath(lid, paint);
        c.drawCircle(22, 22, 3, paint);
        if (hidden) c.drawLine(14, 31, 30, 13, paint);
        eye.post(c);
        placeEye();
    }

    private void ink(int color, float stroke) {
        paint.setColor(color);
        paint.setStrokeWidth(stroke);
        paint.setStyle(stroke > 0 ? Paint.Style.STROKE : Paint.Style.FILL);
    }

    private void text(Canvas c, String s, float left, float base, int color, float size, Typeface face) {
        ink(color, 0);
        paint.setTextSize(size);
        paint.setTypeface(face);
        c.drawText(s, left, base, paint);
    }

    private float measure(String s, float size, Typeface face) {
        paint.setTextSize(size);
        paint.setTypeface(face);
        return paint.measureText(s);
    }

    /** Shortens from the middle, so the start and the extension both stay readable. */
    private String fit(String s, float max, float size, Typeface face) {
        if (measure(s, size, face) <= max) return s;
        for (int keep = s.length() - 1; keep > 1; keep--) {
            String cut = s.substring(0, (keep + 1) / 2) + "…" + s.substring(s.length() - keep / 2);
            if (paint.measureText(cut) <= max) return cut;
        }
        return "…";
    }

    private List<String> wrap(String s, float max, float size, Typeface face) {
        List<String> parts = new ArrayList<>();
        paint.setTextSize(size);
        paint.setTypeface(face);
        while (!s.isEmpty()) {
            int n = Math.max(1, paint.breakText(s, true, max, null));
            if (n < s.length()) {   // prefer to break after a space or a slash
                int cut = Math.max(s.lastIndexOf(' ', n - 1), s.lastIndexOf('/', n - 1)) + 1;
                if (cut > n / 2) n = cut;
            }
            parts.add(s.substring(0, n));
            s = s.substring(n);
        }
        return parts;
    }

    // ---- kinds of line ----

    private void line(Win w, String s, int color, int height, float size, Typeface face) {
        w.items.add(new Item(height, s) {
            void draw(Canvas c, int width) {
                text(c, fit(s, width - 32, size, face), 16, height - 6, color, size, face);
            }
        });
    }

    private void note(Win w, String s, int color) {
        line(w, s, color, 24, 12, regular);
    }

    private void mono(Win w, String s, int color) {
        line(w, s, color, 17, 11, Typeface.MONOSPACE);
    }

    /** Long text over at most four lines. */
    private void paragraph(Win w, String s, int color) {
        List<String> parts = wrap(s, w.width - 32, 12, regular);
        for (int i = 0; i < Math.min(4, parts.size()); i++) note(w, parts.get(i), color);
    }

    private Btn button(String label, Runnable run) {
        return new Btn(label, TEXT, KEY, run);
    }

    private Btn primary(String label, Runnable run) {
        return new Btn(label, DARK, ACCENT, run);
    }

    private Btn confirm(String id, String label, String again, Runnable go) {
        boolean sure = id.equals(armed);
        return new Btn(sure ? again : label, sure ? DANGER : TEXT, KEY, twice(id, go));
    }

    private void buttons(Win w, Btn... all) {
        String[] texts = new String[all.length];
        for (int i = 0; i < all.length; i++) texts[i] = all[i].label;
        w.items.add(new Item(44, texts) {
            private float each(int width) {
                return (width - 16 - 8f * (all.length - 1)) / all.length;
            }

            void draw(Canvas c, int width) {
                float each = each(width);
                for (int i = 0; i < all.length; i++) {
                    float left = 8 + i * (each + 8);
                    ink(all[i].fill, 0);
                    c.drawRoundRect(left, 4, left + each, 40, 10, 10, paint);
                    String s = fit(all[i].label, each - 12, 13, medium);
                    text(c, s, left + (each - paint.measureText(s)) / 2, 27, all[i].color, 13, medium);
                }
            }

            Runnable tap(float x, int width) {
                int i = (int) ((x - 8) / (each(width) + 8));
                return i >= 0 && i < all.length ? all[i].run : null;
            }
        });
    }

    /** Title, optional second line, a value on the right, optional share bar. */
    private void row(Win w, String title, String sub, String right, int rightColor, float share, Runnable run) {
        w.items.add(new Item(44, title, sub, right) {
            void draw(Canvas c, int width) {
                float taken = measure(right, 12, regular);
                float room = width - 40 - taken;
                text(c, fit(title, room, 13, regular), 16, sub.isEmpty() ? 27 : 19, TEXT, 13, regular);
                if (!sub.isEmpty()) {
                    text(c, fit(sub, room, 11, Typeface.MONOSPACE), 16, 35, MUTED, 11, Typeface.MONOSPACE);
                }
                text(c, right, width - 16 - taken, 27, rightColor, 12, regular);
                if (share >= 0) {
                    ink(ACCENT, 0);
                    c.drawRect(16, 41, 16 + (width - 32) * Math.max(share, 0.01f), 43, paint);
                }
            }

            Runnable tap(float x, int width) {
                return run;
            }
        });
    }

    private void menuRow(String label, int color, boolean open, Runnable run) {
        menu.items.add(new Item(40, label) {
            void draw(Canvas c, int width) {
                text(c, label, 16, 25, color, 14, regular);
                if (open) {                      // this window is open
                    ink(ACCENT, 0);
                    c.drawCircle(width - 20, 20, 3, paint);
                }
            }

            Runnable tap(float x, int width) {
                return run;
            }
        });
    }

    private void toggle(Win w, int i) {
        w.items.add(new Item(40, labels[i]) {
            void draw(Canvas c, int width) {
                text(c, fit(labels[i], width - 76, 14, regular), 16, 25, TEXT, 14, regular);
                ink(on[i] ? ACCENT : TRACK, 0);
                c.drawRoundRect(width - 48, 10, width - 16, 30, 10, 10, paint);
                ink(on[i] ? DARK : KNOB, 0);
                c.drawCircle(on[i] ? width - 26 : width - 38, 20, 7, paint);
            }

            Runnable tap(float x, int width) {
                return () -> {
                    on[i] = !on[i];
                    // Goes to the log file. Hook real commands to this line.
                    System.out.println(labels[i] + "=" + (on[i] ? "on" : "off"));
                };
            }
        });
    }

    private void bar(Win w, float share) {
        w.items.add(new Item(16, "progress") {
            void draw(Canvas c, int width) {
                ink(TRACK, 0);
                c.drawRoundRect(16, 6, width - 16, 10, 2, 2, paint);
                ink(ACCENT, 0);
                c.drawRoundRect(16, 6, 16 + (width - 32) * clamp(share, 0, 1), 10, 2, 2, paint);
            }
        });
    }

    // ---- the phone ----

    /** SurfaceControl layers to draw on, and a gesture monitor for touches. */
    static final class Device extends InputEventReceiver implements Screen {
        private final InputMonitor monitor;
        private final SurfaceControl.Transaction tx = new SurfaceControl.Transaction();
        private final float zoom;
        private Panel panel;

        Device(InputMonitor monitor, Looper looper, float zoom) {
            super(monitor.getInputChannel(), looper);
            this.monitor = monitor;
            this.zoom = zoom;
        }

        @Override
        public void onInputEvent(InputEvent event) {
            if (event instanceof MotionEvent && panel != null) {
                MotionEvent m = (MotionEvent) event;
                panel.touch(m.getActionMasked(), m.getRawX(), m.getRawY());
            }
            finishInputEvent(event, true);
        }

        private static DisplayInfo display() {
            return DisplayManagerGlobal.getInstance().getDisplayInfo(0);
        }

        public int width() {
            return display().logicalWidth;
        }

        public int height() {
            return display().logicalHeight;
        }

        public float density() {
            return display().logicalDensityDpi / 160f * zoom;
        }

        public void pilfer() {
            monitor.pilferPointers();
        }

        public void exit() {
            System.exit(0);
        }

        public Layer layer(int width, int height) {
            SurfaceControl control = new SurfaceControl.Builder()
                    .setName("fpanel")
                    .setBufferSize(width, height)
                    .setFormat(PixelFormat.TRANSLUCENT)
                    .build();
            Surface surface = new Surface(control);
            return new Layer() {
                public Canvas lock() {
                    return surface.lockCanvas(null);
                }

                public void post(Canvas c) {
                    surface.unlockCanvasAndPost(c);
                }

                public void place(float x, float y, int z, boolean visible) {
                    tx.setPosition(control, x, y).setLayer(control, z).setVisibility(control, visible).apply();
                }
            };
        }
    }

    public static void main(String[] args) throws Exception {
        Looper.prepare();
        // Outside a normal app the system font map may never get loaded; load it before drawing text.
        for (Method f : Typeface.class.getDeclaredMethods()) {
            if (f.getName().equals("loadPreinstalledSystemFontMap")) {
                f.setAccessible(true);
                f.invoke(null);
            }
        }
        // Hidden API: the class that owns monitorGestureInput moved in Android 14.
        String owner = Build.VERSION.SDK_INT >= 34
                ? "android.hardware.input.InputManagerGlobal"
                : "android.hardware.input.InputManager";
        Object im = Class.forName(owner).getMethod("getInstance").invoke(null);
        InputMonitor monitor = (InputMonitor) im.getClass()
                .getMethod("monitorGestureInput", String.class, int.class)
                .invoke(im, "fpanel", 0);
        Device device = new Device(monitor, Looper.myLooper(), percent(System.getenv("PANEL_SIZE")) / 100f);
        device.panel = new Panel(device, new Handler(Looper.myLooper()), args);
        device.panel.watchRotation();
        Looper.loop();
    }
}
