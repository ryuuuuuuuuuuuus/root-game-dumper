import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Drives the real panel with touches, against a fake game, with the real Dumper in its own JVM. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class PanelTest {
    private static final float D = 3 * Panel.SIZE / 100f;   // a 3x phone

    private static class FakeLayer implements Panel.Layer {
        final Bitmap bitmap;
        float x, y;
        int z;
        boolean visible;

        FakeLayer(int w, int h) {
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        }

        public Canvas lock() {
            return new Canvas(bitmap);
        }

        public void post(Canvas c) {
        }

        public void place(float x, float y, int z, boolean visible) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.visible = visible;
        }
    }

    private static class FakeScreen implements Panel.Screen {
        int width = 1236, height = 2745, pilfers;
        boolean exited;
        final List<FakeLayer> layers = new ArrayList<>();

        public int width() {
            return width;
        }

        public int height() {
            return height;
        }

        public float density() {
            return D;
        }

        public Panel.Layer layer(int w, int h) {
            FakeLayer l = new FakeLayer(w, h);
            layers.add(l);
            return l;
        }

        public void pilfer() {
            pilfers++;
        }

        public void exit() {
            exited = true;
        }
    }

    private final FakeScreen screen = new FakeScreen();
    private Panel panel;

    @Test
    public void everyFlow() throws Exception {
        assertEquals(Panel.SIZE, Panel.percent(null));
        assertEquals(Panel.SIZE, Panel.percent("big"));
        assertEquals(60, Panel.percent("60"));
        assertEquals(50, Panel.percent("1"));
        assertEquals(150, Panel.percent("999"));
        panel = new Panel(screen, new Handler(Looper.getMainLooper()), new String[]{"Menu 1"});
        panel.dumper = new String[]{"java", "-cp", System.getenv("TEST_CLASSES"), "Dumper"};
        panel.packageManager = new String[]{System.getenv("TEST_PM")};
        panel.out = System.getenv("TEST_OUT");
        File game = new File(panel.out, "com.test.game");
        FakeLayer eye = screen.layers.get(screen.layers.size() - 1);
        idle();
        assertTrue(panel.menu.open);
        assertEquals(Integer.MAX_VALUE, eye.z);
        Bitmap start = shot();

        // Games: only running third-party apps are listed; picking one opens Dump.
        tap(panel.menu, "Games");
        await(() -> panel.running != null);
        assertEquals(1, panel.running.size());
        assertNotNull(find(panel.games, "Unity IL2CPP"));
        Bitmap games = shot();
        tap(panel.games, "com.test.game");
        assertEquals("com.test.game", panel.game);
        assertFalse(panel.games.open);
        assertTrue(panel.dump.open);

        // Every dump button.
        tap(panel.dump, "Libraries");
        await(() -> find(panel.dump, "libil2cpp.so") != null);
        assertNotNull(find(panel.dump, "libUnreal.so"));
        Bitmap libraries = shot();
        dumpAndWait("Auto dump");
        assertTrue(tree(game), tree(game).contains("libil2cpp.fixed.so"));
        assertTrue(tree(game), tree(game).contains("global-metadata_apk.dat"));
        dumpAndWait("Unity metadata");
        tap(panel.dump, "Memory");
        await(() -> find(panel.dump, "Dump memory now") != null);
        dumpAndWait("Dump memory now");
        assertTrue(tree(game), tree(game).contains("/memory/"));
        dumpAndWait("Memory map");
        dumpAndWait("Copy APK files");
        assertTrue(tree(game), tree(game).contains("base.apk"));
        dumpAndWait("Offsets only");
        assertTrue(tree(game), tree(game).contains("offsets.txt"));
        dumpAndWait("Key offsets");
        assertTrue(tree(game), tree(game).contains("key_offsets.txt"));
        dumpAndWait("libil2cpp.so");
        Bitmap dumped = shot();

        // Files: compare the two newest offset dumps, extract strings, delete with two taps, delete all.
        dumpAndWait("Offsets only");
        tap(panel.menu, "Files");
        await(() -> find(panel.files, "libil2cpp.fixed.so") != null);
        tap(panel.files, "Compare dumps");
        await(() -> panel.job == null && find(panel.files, "changes.txt") != null);
        tap(panel.files, "libil2cpp.fixed.so");
        tap(panel.files, "Extract strings");
        await(() -> panel.job == null && find(panel.files, "libil2cpp.fixed.so.strings.txt") != null);
        tap(panel.files, "libil2cpp.fixed.so.strings.txt");
        tap(panel.files, "Delete");
        assertTrue(tree(game).contains(".strings.txt"));          // one tap deletes nothing
        Bitmap filesShot = shot();
        tap(panel.files, "Tap again");
        await(() -> panel.job == null && button(panel.files, "libil2cpp.fixed.so.strings.txt") == null);
        assertFalse(tree(game).contains(".strings.txt"));
        tap(panel.files, "Delete all dumps of this game");
        tap(panel.files, "Tap again to delete all");
        await(() -> panel.job == null && find(panel.files, "No dumps yet") != null);
        assertFalse(game.exists());
        tapAt(panel.files, panel.files.width - 20, 20);           // close
        assertFalse(panel.files.open);
        assertFalse(layer(panel.files).visible);

        // Log: scroll by dragging the body, move by dragging the title, minimise, reopen.
        tap(panel.menu, "Log");
        assertTrue(panel.log.content > 400);
        float x = panel.log.x + 100 * D, body = panel.log.y + 300 * D;
        drag(x, body, x, body - 120 * D);
        assertEquals(120, panel.log.scroll, 1);
        float beforeX = panel.log.x, beforeY = panel.log.y;
        float title = panel.log.y + 20 * D;
        drag(x, title, x - 10 * D, title + 30 * D);
        assertEquals(beforeX - 10 * D, panel.log.x, 1);
        assertEquals(beforeY + 30 * D, panel.log.y, 1);
        tapAt(panel.log, panel.log.width - 56, 20);               // minimise
        assertTrue(panel.log.mini);
        assertEquals(Panel.HEAD, panel.height(panel.log));
        tap(panel.menu, "Log");
        assertFalse(panel.log.mini);

        // Your own on/off buttons still work.
        tap(panel.menu, "Menu 1");
        assertTrue(panel.on[0]);

        // The eye hides every window but never itself, and hidden windows let touches through.
        float eyeX = screen.width - panel.eyeRight - 22 * D, eyeY = panel.eyeY + 22 * D;
        touch(eyeX, eyeY);
        assertTrue(panel.hidden);
        assertTrue(eye.visible);
        for (FakeLayer l : screen.layers) if (l != eye) assertFalse(l.visible);
        Bitmap hidden = shot();
        int pilfers = screen.pilfers;
        touch(panel.menu.x + 30 * D, panel.menu.y + 20 * D);
        assertEquals(pilfers, screen.pilfers);
        touch(eyeX, eyeY);
        assertTrue(layer(panel.menu).visible);
        drag(eyeX, eyeY, eyeX - 100 * D, eyeY + 50 * D);
        assertFalse(panel.hidden);                                // a drag is not a tap
        assertEquals(112 * D, panel.eyeRight, 1);
        drag(eyeX - 100 * D, eyeY + 50 * D, eyeX, eyeY);

        // Landscape: everything stays on screen and sections sit beside the menu.
        screen.width = 2745;
        screen.height = 1236;
        panel.relayout();
        panel.openSection(panel.dump);
        idle();
        for (Panel.Win w : panel.order) {
            if (!w.open) continue;
            assertTrue(w.title, w.x >= 0 && w.y >= 0 && w.x + w.width * D <= screen.width
                    && w.y + panel.height(w) * D <= screen.height);
            if (w != panel.menu) assertTrue(w.title, w.x >= panel.menu.x + panel.menu.width * D);
        }
        assertTrue(eye.x + 44 * D <= screen.width && eye.x > screen.width / 2f);
        save(shot(), "land.png", 2);
        screen.width = 1236;
        screen.height = 2745;
        panel.relayout();

        // Cancel a job that would run for a long time.
        panel.dumper = new String[]{"sh", "-c", "exec sleep 30", "x"};
        tap(panel.menu, "Dump");
        tap(panel.dump, "Memory map");
        assertNotNull(panel.job);
        tap(panel.dump, "Cancel");
        assertNull(panel.job);
        assertTrue(panel.status, panel.status.startsWith("Cancelled"));

        // Stop needs two taps.
        tap(panel.menu, "Stop panel");
        assertFalse(screen.exited);
        tap(panel.menu, "Tap again to stop");
        assertTrue(screen.exited);

        sheet(start, games, libraries, dumped, filesShot, hidden);
    }

    // ---- helpers ----

    private void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    private void await(BooleanSupplier done) throws InterruptedException {
        for (int i = 0; i < 600; i++) {
            idle();
            if (done.getAsBoolean()) return;
            Thread.sleep(50);
        }
        fail("timed out; status: " + panel.status + "; log: " + panel.lines);
    }

    private static String tree(File dir) {
        StringBuilder s = new StringBuilder(dir.getPath()).append(dir.isDirectory() ? "/" : "").append('\n');
        File[] kids = dir.listFiles();
        if (kids != null) for (File k : kids) s.append(tree(k));
        return s.toString();
    }

    private void dumpAndWait(String label) throws InterruptedException {
        tap(panel.dump, label);
        assertNotNull("no job for " + label, panel.job);
        await(() -> panel.job == null);
        for (String line : panel.lines) assertFalse(line, line.startsWith("Error"));
    }

    /** The line saying text; a button or row wins over a status line with the same words. */
    private Panel.Item find(Panel.Win w, String text) {
        Panel.Item plain = button(w, text);
        if (plain != null) return plain;
        for (Panel.Item item : w.items) {
            for (String t : item.texts) if (t.equals(text)) return item;
        }
        return null;
    }

    private Panel.Item button(Panel.Win w, String text) {
        for (Panel.Item item : w.items) {
            for (String t : item.texts) {
                if (t.equals(text) && item.tap(w.width / 2f, w.width) != null) return item;
            }
        }
        return null;
    }

    private FakeLayer layer(Panel.Win w) {
        return (FakeLayer) w.layer;
    }

    private void touch(float x, float y) {
        panel.touch(0, x, y);
        panel.touch(1, x, y);
        idle();
    }

    private void drag(float x, float y, float toX, float toY) {
        panel.touch(0, x, y);
        panel.touch(2, (x + toX) / 2, (y + toY) / 2);
        panel.touch(2, toX, toY);
        panel.touch(1, toX, toY);
        idle();
    }

    private void tapAt(Panel.Win w, float xDp, float yDp) {
        touch(w.x + xDp * D, w.y + yDp * D);
    }

    /** Taps the line that says label, scrolling it into view with a real drag first. */
    private void tap(Panel.Win w, String label) {
        idle();
        Panel.Item item = find(w, label);
        assertNotNull("no " + label + " in " + w.title, item);
        int column = 0, columns = 1;
        if (item.texts.length == 2) {                              // a pair of buttons
            columns = 2;
            column = item.texts[1].equals(label) ? 1 : 0;
        }
        float top = 0;
        for (Panel.Item each : w.items) {
            if (each == item) break;
            top += each.h;
        }
        float view = panel.height(w) - Panel.HEAD - Panel.PAD;
        // Another window may cover this one: a tap on its title brings it forward.
        tapAt(w, 30, 20);
        float want = Math.max(0, Math.min(top + item.h / 2f - view / 2, w.content - view));
        if (top < w.scroll || top + item.h > w.scroll + view) {
            float from = w.y + (Panel.HEAD + view / 2) * D;
            drag(w.x + 100 * D, from, w.x + 100 * D, from - (want - w.scroll) * D);
        }
        float x = w.width * (column + 0.5f) / columns;
        tapAt(w, x, Panel.HEAD + top - w.scroll + item.h / 2f);
    }

    private Bitmap shot() {
        idle();
        Bitmap b = Bitmap.createBitmap(screen.width, screen.height, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawColor(0xFF3C6B57);                                   // stands in for a game
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        java.util.Random r = new java.util.Random(7);
        for (int i = 0; i < 40; i++) {
            p.setColor(r.nextBoolean() ? 0xFF2C4A6E : 0xFF8FB3A1);
            c.drawCircle(r.nextInt(screen.width), r.nextInt(screen.height), 60 + r.nextInt(200), p);
        }
        List<FakeLayer> sorted = new ArrayList<>(screen.layers);
        sorted.sort(Comparator.comparingInt(l -> l.z));
        for (FakeLayer l : sorted) if (l.visible) c.drawBitmap(l.bitmap, l.x, l.y, null);
        return b;
    }

    private static void save(Bitmap b, String name, int shrink) throws Exception {
        try (FileOutputStream out = new FileOutputStream("target/" + name)) {
            Bitmap.createScaledBitmap(b, b.getWidth() / shrink, b.getHeight() / shrink, true)
                    .compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }

    private static void sheet(Bitmap... shots) throws Exception {
        int w = shots[0].getWidth(), h = shots[0].getHeight(), gap = 30;
        Bitmap all = Bitmap.createBitmap(shots.length * (w + gap) - gap, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(all);
        c.drawColor(0xFFFFFFFF);
        for (int i = 0; i < shots.length; i++) c.drawBitmap(shots[i], i * (w + gap), 0, null);
        save(all, "sheet.png", 3);
    }
}
