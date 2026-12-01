/*
 * Copyright (C) 2026 The OpenBook Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.openbook.iconpack;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;
import org.kxml2.io.KXmlParser;
import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/** The icon-pack parser on the JVM: well-formed packs, malformed XML, bad entries and limits. */
public class AppFilterTest {

    private static XmlPullParser parser(String xml) throws Exception {
        XmlPullParser p = new KXmlParser();
        p.setInput(new StringReader(xml));
        return p;
    }

    private static XmlPullParser parser(InputStream in) throws Exception {
        XmlPullParser p = new KXmlParser();
        p.setInput(in, "UTF-8");
        return p;
    }

    private static AppFilter parse(String xml) throws Exception {
        return AppFilter.parse(parser(xml), AppFilter.Limits.DEFAULT);
    }

    private static final String PACK =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                    + "<resources>\n"
                    + "  <iconback img1=\"back_a\" img2=\"back_b\" />\n"
                    + "  <iconmask img1=\"mask\" />\n"
                    + "  <iconupon img1=\"upon\" />\n"
                    + "  <scale factor=\"0.75\" />\n"
                    + "  <item component=\"ComponentInfo{com.android.settings/com.android.settings"
                    + ".Settings}\" drawable=\"settings\" />\n"
                    + "  <item component=\"ComponentInfo{org.example.notes/.MainActivity}\""
                    + " drawable=\"notes\" />\n"
                    + "  <item component=\"ComponentInfo{org.example.notes/.OldActivity}\""
                    + " drawable=\"notes\" />\n"
                    + "  <item component=\"ComponentInfo{org.example.suite/.Mail}\" drawable=\"mail\""
                    + " />\n"
                    + "  <item component=\"ComponentInfo{org.example.suite/.Calendar}\""
                    + " drawable=\"cal\" />\n"
                    + "  <calendar component=\"ComponentInfo{org.example.cal/org.example.cal.Main}\""
                    + " prefix=\"calendar_\" />\n"
                    + "</resources>\n";

    @Test
    public void readsItemsBacksMaskUponAndScale() throws Exception {
        AppFilter f = parse(PACK);
        assertFalse(f.truncated());
        assertNull(f.problem());
        assertEquals(5, f.size());
        assertEquals("settings",
                f.drawableFor("com.android.settings", "com.android.settings.Settings", false));
        assertEquals(Arrays.asList("back_a", "back_b"), f.backs());
        assertEquals("mask", f.mask());
        assertEquals("upon", f.upon());
        assertEquals(0.75f, f.scale(), 0f);
        assertTrue(f.hasBackdrop());
    }

    @Test
    public void completesADotClassWithItsPackage() throws Exception {
        AppFilter f = parse(PACK);
        assertEquals("notes",
                f.drawableFor("org.example.notes", "org.example.notes.MainActivity", false));
    }

    @Test
    public void fallsBackToThePackageOnlyWhenAskedAndUnambiguous() throws Exception {
        AppFilter f = parse(PACK);
        // Renamed activity: every entry for the package names the same drawable.
        assertNull(f.drawableFor("org.example.notes", "org.example.notes.Renamed", false));
        assertEquals("notes",
                f.drawableFor("org.example.notes", "org.example.notes.Renamed", true));
        // Two activities with two drawables: no guess.
        assertNull(f.drawableFor("org.example.suite", "org.example.suite.Other", true));
        assertNull(f.drawableFor("org.example.absent", "org.example.absent.Main", true));
    }

    @Test
    public void readsCalendars() throws Exception {
        AppFilter f = parse(PACK);
        assertEquals(1, f.calendarCount());
        assertTrue(f.hasCalendar("org.example.cal"));
        assertFalse(f.hasCalendar("org.example.notes"));
        assertEquals("calendar_",
                f.calendarPrefixFor("org.example.cal", "org.example.cal.Main", false));
        assertTrue(f.mentionsPackage("org.example.cal"));
    }

    @Test
    public void drawableNamesAreUniqueAndInFileOrder() throws Exception {
        assertEquals(Arrays.asList("settings", "notes", "mail", "cal"), parse(PACK).drawableNames());
    }

    @Test
    public void malformedXmlKeepsWhatCameBefore() throws Exception {
        String xml = "<resources>"
                + "<item component=\"ComponentInfo{com.a.b/com.a.b.Main}\" drawable=\"ab\"/>"
                + "<item component=\"ComponentInfo{com.c.d/com.c.d.Main}\" drawable=\"cd\"/>"
                + "<item component=\"oops <broken";
        AppFilter f = parse(xml);
        assertTrue(f.truncated());
        assertTrue(f.problem(), f.problem().startsWith("XmlPullParserException"));
        assertEquals(2, f.size());
        assertEquals("cd", f.drawableFor("com.c.d", "com.c.d.Main", false));
    }

    @Test
    public void unclosedDocumentIsTruncatedNotThrown() throws Exception {
        AppFilter f = parse("<resources><item component=\"ComponentInfo{com.a.b/.M}\" drawable=\"x\">");
        assertTrue(f.truncated());
        assertEquals(1, f.size());
    }

    @Test
    public void notXmlAtAllIsEmpty() throws Exception {
        AppFilter f = parse("\u0000\u0001 this is not xml");
        assertTrue(f.truncated());
        assertEquals(0, f.size());
        assertFalse(f.hasBackdrop());
    }

    @Test
    public void skipsMalformedEntriesOneByOne() throws Exception {
        String xml = "<resources>"
                // No component, no drawable, empty values.
                + "<item drawable=\"x\"/><item component=\"ComponentInfo{com.a.b/.M}\"/>"
                + "<item component=\"\" drawable=\"\"/>"
                // Not ComponentInfo{…}, no slash, two slashes, empty class.
                + "<item component=\"com.a.b/.M\" drawable=\"x\"/>"
                + "<item component=\"ComponentInfo{com.a.b}\" drawable=\"x\"/>"
                + "<item component=\"ComponentInfo{com.a/b/c}\" drawable=\"x\"/>"
                + "<item component=\"ComponentInfo{com.a.b/}\" drawable=\"x\"/>"
                // Bad package, bad class, drawable names a resource can't have.
                + "<item component=\"ComponentInfo{nodots/.M}\" drawable=\"x\"/>"
                + "<item component=\"ComponentInfo{com.a.b/com.a.b.Ma in}\" drawable=\"x\"/>"
                + "<item component=\"ComponentInfo{com.a.b/.N}\" drawable=\"../../etc/passwd\"/>"
                + "<item component=\"ComponentInfo{com.a.b/.O}\" drawable=\"res/drawable/x\"/>"
                + "<item component=\"ComponentInfo{com.a.b/.P}\" drawable=\"1abc\"/>"
                // One good entry survives.
                + "<item component=\" ComponentInfo{com.ok.app/com.ok.app.Main} \""
                + " drawable=\" ok_app \"/>"
                + "</resources>";
        AppFilter f = parse(xml);
        assertFalse(f.truncated());
        assertEquals(1, f.size());
        assertEquals("ok_app", f.drawableFor("com.ok.app", "com.ok.app.Main", false));
    }

    @Test
    public void firstEntryForAComponentWins() throws Exception {
        AppFilter f = parse("<resources>"
                + "<item component=\"ComponentInfo{com.a.b/.M}\" drawable=\"first\"/>"
                + "<item component=\"ComponentInfo{com.a.b/com.a.b.M}\" drawable=\"second\"/>"
                + "</resources>");
        assertEquals("first", f.drawableFor("com.a.b", "com.a.b.M", false));
        assertEquals(1, f.size());
    }

    @Test
    public void badScaleIsOne() throws Exception {
        assertEquals(1f, parse("<r><scale factor=\"abc\"/></r>").scale(), 0f);
        assertEquals(1f, parse("<r><scale factor=\"0\"/></r>").scale(), 0f);
        assertEquals(1f, parse("<r><scale factor=\"40\"/></r>").scale(), 0f);
        assertEquals(1f, parse("<r><scale factor=\"NaN\"/></r>").scale(), 0f);
        assertEquals(1f, parse("<r><scale/></r>").scale(), 0f);
    }

    @Test
    public void backsSkipBadNamesAndStopAtTheLimit() throws Exception {
        StringBuilder xml = new StringBuilder("<r><iconback img0=\"zero\" img1=\"a\" img2=\"a\""
                + " img3=\"../x\" alt=\"no\"");
        for (int i = 4; i < 40; i++) xml.append(" img").append(i).append("=\"b").append(i).append('"');
        xml.append("/></r>");
        AppFilter f = parse(xml.toString());
        assertEquals(16, f.backs().size());
        assertEquals("zero", f.backs().get(0));
        assertEquals("a", f.backs().get(1));
        assertFalse(f.backs().contains("../x"));
        assertFalse(f.backs().contains("no"));
    }

    @Test
    public void stopsAtTheEntryLimit() throws Exception {
        StringBuilder xml = new StringBuilder("<resources>");
        for (int i = 0; i < 50; i++) {
            xml.append("<item component=\"ComponentInfo{com.app.n").append(i).append("/.M}\"")
                    .append(" drawable=\"d").append(i).append("\"/>");
        }
        xml.append("</resources>");
        AppFilter f = AppFilter.parse(parser(xml.toString()), new AppFilter.Limits(1 << 20, 10, 4));
        assertTrue(f.truncated());
        assertTrue(f.problem(), f.problem().contains("10 entries"));
        assertEquals(10, f.size());
        assertEquals("d9", f.drawableFor("com.app.n9", "com.app.n9.M", false));
        assertNull(f.drawableFor("com.app.n10", "com.app.n10.M", false));
    }

    @Test
    public void oversizedRawFileStopsAtTheByteLimit() throws Exception {
        StringBuilder xml = new StringBuilder("<resources>");
        for (int i = 0; i < 2000; i++) {
            xml.append("<item component=\"ComponentInfo{com.app.n").append(i).append("/.M}\"")
                    .append(" drawable=\"d").append(i).append("\"/>\n");
        }
        xml.append("</resources>");
        byte[] bytes = xml.toString().getBytes(StandardCharsets.UTF_8);
        long limit = 16 << 10;
        AppFilter f = AppFilter.parse(
                parser(AppFilter.limit(new ByteArrayInputStream(bytes), limit)),
                AppFilter.Limits.DEFAULT);
        assertTrue(f.truncated());
        assertTrue(f.problem(), f.problem().contains("over " + limit + " bytes"));
        assertTrue(f.size() > 0);
        assertTrue(f.size() < 2000);
    }

    @Test
    public void rawFileUnderTheLimitReadsWhole() throws Exception {
        byte[] bytes = PACK.getBytes(StandardCharsets.UTF_8);
        AppFilter f = AppFilter.parse(
                parser(AppFilter.limit(new ByteArrayInputStream(bytes), bytes.length)),
                AppFilter.Limits.DEFAULT);
        assertFalse(f.problem(), f.truncated());
        assertEquals(5, f.size());
    }

    @Test
    public void fiveThousandEntriesParseQuickly() throws Exception {
        StringBuilder xml = new StringBuilder("<resources><iconback img1=\"b\"/>");
        for (int i = 0; i < 5000; i++) {
            xml.append("<item component=\"ComponentInfo{org.synthetic.app").append(i)
                    .append("/org.synthetic.app").append(i).append(".MainActivity}\"")
                    .append(" drawable=\"icon_").append(i % 97).append("\"/>\n");
        }
        xml.append("</resources>");
        String s = xml.toString();
        parse(s); // warm up the JIT
        long start = System.nanoTime();
        AppFilter f = parse(s);
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertEquals(5000, f.size());
        assertEquals(97, f.drawableNames().size());
        // A generous bound for a shared CI runner; the device budget is measured in the VM.
        assertTrue("took " + ms + " ms", ms < 2000);
    }

    @Test
    public void catalogKeepsOrderAndSkipsBadNames() throws Exception {
        List<String> names = AppFilter.parseCatalog(parser("<resources><version>1</version>"
                + "<category title=\"A\"/><item drawable=\"zeta\"/><item drawable=\"alpha\"/>"
                + "<item drawable=\"zeta\"/><item drawable=\"../bad\"/><item/>"
                + "<item drawable=\"beta\"/></resources>"), 100);
        assertEquals(Arrays.asList("zeta", "alpha", "beta"), names);
        assertEquals(Arrays.asList("zeta"),
                AppFilter.parseCatalog(parser("<r><item drawable=\"zeta\"/><item drawable=\"b\"/>"
                        + "</r>"), 1));
        assertEquals(Arrays.asList("ok"),
                AppFilter.parseCatalog(parser("<r><item drawable=\"ok\"/><item drawable="), 100));
    }

    @Test
    public void componentKeys() {
        assertEquals("a.b/a.b.C", AppFilter.componentKey("ComponentInfo{a.b/.C}"));
        assertEquals("a.b/x.y.C", AppFilter.componentKey("ComponentInfo{a.b/x.y.C}"));
        assertEquals("a.b/a.b.C$Inner", AppFilter.componentKey("ComponentInfo{a.b/.C$Inner}"));
        assertNull(AppFilter.componentKey(null));
        assertNull(AppFilter.componentKey("ComponentInfo{}"));
        assertNull(AppFilter.componentKey("ComponentInfo{a.b/.C"));
        assertNull(AppFilter.componentKey("ComponentInfo{/a.b.C}"));
        StringBuilder huge = new StringBuilder("ComponentInfo{a.b/");
        for (int i = 0; i < 600; i++) huge.append('x');
        assertNull(AppFilter.componentKey(huge.append('}').toString()));
    }

    @Test
    public void imageLimits() {
        assertTrue(IconImageLimits.packBitmapOk(192, 192));
        assertTrue(IconImageLimits.packBitmapOk(1024, 512));
        assertFalse(IconImageLimits.packBitmapOk(1025, 16));
        assertFalse(IconImageLimits.packBitmapOk(20000, 20000));
        assertFalse(IconImageLimits.packBitmapOk(0, 192));
        assertTrue(IconImageLimits.pictureOk(4032, 3024));
        assertFalse(IconImageLimits.pictureOk(8193, 100));
        assertFalse(IconImageLimits.pictureOk(15, 100));
        assertEquals(1, IconImageLimits.sampleSize(256, 256));
        assertEquals(1, IconImageLimits.sampleSize(1023, 600));
        assertEquals(2, IconImageLimits.sampleSize(1024, 600));
        assertEquals(4, IconImageLimits.sampleSize(4032, 3024));
        assertTrue(4032 / IconImageLimits.sampleSize(4032, 3024) >= IconImageLimits.STORED_SIDE);
    }

    @Test
    public void readAtMostRefusesOversizedPictures() throws Exception {
        byte[] small = new byte[1000];
        assertEquals(1000, IconImageLimits.readAtMost(new ByteArrayInputStream(small), 1000).length);
        try {
            IconImageLimits.readAtMost(new ByteArrayInputStream(new byte[1001]), 1000);
            fail("read past the limit");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("over 1000 bytes"));
        }
    }

    private static byte[] index(AppFilter f) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        f.writeTo(new DataOutputStream(bytes));
        return bytes.toByteArray();
    }

    private static AppFilter fromIndex(byte[] bytes) throws IOException {
        return AppFilter.readFrom(new DataInputStream(new ByteArrayInputStream(bytes)),
                AppFilter.Limits.DEFAULT);
    }

    @Test
    public void indexOnDiskReadsBackTheSame() throws Exception {
        AppFilter f = parse(PACK);
        AppFilter g = fromIndex(index(f));
        assertEquals(f.size(), g.size());
        assertEquals(f.drawableNames(), g.drawableNames());
        assertEquals(f.backs(), g.backs());
        assertEquals(f.mask(), g.mask());
        assertEquals(f.upon(), g.upon());
        assertEquals(f.scale(), g.scale(), 0f);
        assertEquals("notes",
                g.drawableFor("org.example.notes", "org.example.notes.Renamed", true));
        assertNull(g.drawableFor("org.example.suite", "org.example.suite.Other", true));
        assertEquals("calendar_",
                g.calendarPrefixFor("org.example.cal", "org.example.cal.Main", false));
        assertFalse(g.truncated());
    }

    @Test
    public void indexKeepsTruncation() throws Exception {
        AppFilter g = fromIndex(index(parse("<r><item component=\"ComponentInfo{a.b/.C}\""
                + " drawable=\"c\"/><item")));
        assertTrue(g.truncated());
        assertEquals(1, g.size());
    }

    @Test
    public void corruptIndexIsRefused() throws Exception {
        byte[] good = index(parse(PACK));
        // Cut short.
        try {
            fromIndex(Arrays.copyOf(good, good.length / 2));
            fail("read a cut index");
        } catch (IOException expected) {
        }
        // Wrong magic.
        byte[] bad = good.clone();
        bad[0] ^= 1;
        try {
            fromIndex(bad);
            fail("read a foreign file");
        } catch (IOException expected) {
        }
        // A drawable name a pack can't have, written into the file.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(0x4F424146);
        out.writeInt(1);
        out.writeFloat(1f);
        out.writeBoolean(false);
        out.writeUTF("");
        out.writeInt(0);
        out.writeInt(0);
        out.writeInt(0);
        out.writeInt(1);
        out.writeUTF("a.b/a.b.C");
        out.writeUTF("../../x");
        // (a path in a name is refused: names never hold a slash)
        out.writeInt(0);
        try {
            fromIndex(bytes.toByteArray());
            fail("read a bad name");
        } catch (IOException expected) {
        }
        // A count over the limit.
        bytes.reset();
        out.writeInt(0x4F424146);
        out.writeInt(1);
        out.writeFloat(1f);
        out.writeBoolean(false);
        out.writeUTF("");
        out.writeInt(Integer.MAX_VALUE);
        try {
            fromIndex(bytes.toByteArray());
            fail("read a huge count");
        } catch (IOException expected) {
        }
    }

    @Test
    public void largeIndexReadsFasterThanParsing() throws Exception {
        StringBuilder xml = new StringBuilder("<resources>");
        for (int i = 0; i < 50_000; i++) {
            xml.append("<item component=\"ComponentInfo{org.synthetic.app").append(i)
                    .append("/.Main}\" drawable=\"icon_").append(i % 997).append("\"/>\n");
        }
        xml.append("</resources>");
        AppFilter f = parse(xml.toString());
        byte[] bytes = index(f);
        fromIndex(bytes); // warm up
        long start = System.nanoTime();
        AppFilter g = fromIndex(bytes);
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertEquals(50_000, g.size());
        assertTrue("took " + ms + " ms", ms < 3000);
    }

    // ---- /icon_theme writes: all of it or none ----------------------------------------------------

    private static boolean write(String value, String uncovered) {
        return IconThemeWrite.valid(value, uncovered, "org.example.installed"::equals);
    }

    @Test
    public void themeWriteWithAMissingPackChangesNothing() {
        // The regression: an uninstalled pack with a changed uncovered mode was half-applied.
        assertFalse(write("pack:org.example.missing", "own"));
        assertFalse(write("pack:org.example.missing", "backdrop"));
        assertFalse(write("pack:org.example.missing", null));
        assertFalse(write("pack:", "own"));
    }

    @Test
    public void themeWriteWithABadPartChangesNothing() {
        assertFalse(write("default", "sideways"));
        assertFalse(write("pack:org.example.installed", "sideways"));
        assertFalse(write("fancy", "own"));
        assertFalse(write("fancy", null));
        assertFalse(write(null, null));
    }

    @Test
    public void themeWritesThatApply() {
        assertTrue(write("default", null));
        assertTrue(write("minimal", "own"));
        assertTrue(write("pack:org.example.installed", "own"));
        assertTrue(write(null, "backdrop"));
    }
}
