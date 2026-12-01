/*
 * Copyright (C) 2026 The OpenBook Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.openbook.iconpack;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What an icon pack says about the apps it draws: its {@code appfilter.xml}, read into an index.
 *
 * <p>The format is the one icon packs have shared for years. Each {@code <item>} maps an activity,
 * written {@code ComponentInfo{package/class}}, to a drawable in the pack. {@code <calendar>} maps an
 * activity to a prefix; the drawable for a day is the prefix and the day of the month, 1 to 31.
 * {@code <iconback>}, {@code <iconmask>}, {@code <iconupon>} and {@code <scale>} describe how the pack
 * draws an app it has no icon for: the app's icon, scaled by the factor, on one of the backs, with
 * the mask's opaque pixels cut from it and the upon image on top.
 *
 * <p>The file comes from an app the person installed, so nothing in it is trusted. The parser never
 * throws: it keeps what it read before an XML error or a limit, and says so ({@link #truncated}).
 * Entries with a malformed component or drawable name are skipped one by one. Drawables are only
 * named here; whether a pack really has one is for the caller to check.
 *
 * <p>Plain Java with no Android dependency beyond the XmlPullParser interface, so it is unit-tested
 * on the JVM in OpenBook Launcher's CI.
 */
public final class AppFilter {

    /** Limits a parse keeps. */
    public static final class Limits {
        /** Bytes read from a raw {@code assets/appfilter.xml}. */
        public final long maxBytes;
        /** {@code <item>} and {@code <calendar>} entries kept. */
        public final int maxEntries;
        /** Images in each of {@code <iconback>}, {@code <iconmask>} and {@code <iconupon>}. */
        public final int maxImages;

        public Limits(long maxBytes, int maxEntries, int maxImages) {
            this.maxBytes = maxBytes;
            this.maxEntries = maxEntries;
            this.maxImages = maxImages;
        }

        /**
         * The limits a pack is read with. The largest public packs list about 40,000 entries in
         * about 6 MB; these leave room for that and stop a hostile file early.
         */
        public static final Limits DEFAULT = new Limits(16L << 20, 100_000, 16);
    }

    static final String COMPONENT_PREFIX = "ComponentInfo{";
    private static final int MAX_COMPONENT_LENGTH = 512;
    private static final int MAX_NAME_LENGTH = 128;
    private static final float MIN_SCALE = 0.1f;
    private static final float MAX_SCALE = 1.5f;
    // A resource entry name as aapt2 accepts it.
    private static final Pattern DRAWABLE_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_.]*");
    private static final Pattern PACKAGE =
            Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+");
    private static final Pattern CLASS_NAME =
            Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*");
    /** Marks a package whose entries name more than one drawable. */
    private static final String AMBIGUOUS = "";

    private final Map<String, String> mComponents;
    private final Map<String, String> mPackages;
    private final Map<String, String> mCalendars;
    private final Map<String, String> mCalendarPackages;
    private final List<String> mBacks;
    private final List<String> mMasks;
    private final List<String> mUpons;
    private final float mScale;
    private final boolean mTruncated;
    private final String mProblem;

    private AppFilter(Builder b) {
        mComponents = Collections.unmodifiableMap(b.components);
        mPackages = Collections.unmodifiableMap(b.packages);
        mCalendars = Collections.unmodifiableMap(b.calendars);
        mCalendarPackages = Collections.unmodifiableMap(b.calendarPackages);
        mBacks = Collections.unmodifiableList(b.backs);
        mMasks = Collections.unmodifiableList(b.masks);
        mUpons = Collections.unmodifiableList(b.upons);
        mScale = b.scale;
        mTruncated = b.truncated;
        mProblem = b.problem;
    }

    /** An empty filter: a pack with no {@code appfilter.xml} draws nothing. */
    public static final AppFilter EMPTY = new AppFilter(new Builder());

    /**
     * Reads an {@code appfilter.xml} from {@code parser}. Never throws; see {@link #truncated()}.
     */
    public static AppFilter parse(XmlPullParser parser, Limits limits) {
        Builder b = new Builder();
        int depth = 0;
        boolean sawElement = false;
        try {
            int type;
            while ((type = parser.next()) != XmlPullParser.END_DOCUMENT) {
                if (type == XmlPullParser.END_TAG) depth--;
                if (type != XmlPullParser.START_TAG) continue;
                depth++;
                sawElement = true;
                switch (parser.getName()) {
                    case "item":
                        if (b.entries >= limits.maxEntries) {
                            b.stop("more than " + limits.maxEntries + " entries");
                            return new AppFilter(b);
                        }
                        b.addItem(parser.getAttributeValue(null, "component"),
                                parser.getAttributeValue(null, "drawable"));
                        break;
                    case "calendar":
                        if (b.entries >= limits.maxEntries) {
                            b.stop("more than " + limits.maxEntries + " entries");
                            return new AppFilter(b);
                        }
                        b.addCalendar(parser.getAttributeValue(null, "component"),
                                parser.getAttributeValue(null, "prefix"));
                        break;
                    case "iconback":
                        readImages(parser, b.backs, limits.maxImages);
                        break;
                    case "iconmask":
                        readImages(parser, b.masks, limits.maxImages);
                        break;
                    case "iconupon":
                        readImages(parser, b.upons, limits.maxImages);
                        break;
                    case "scale":
                        b.scale = parseScale(parser.getAttributeValue(null, "factor"));
                        break;
                    default:
                        break;
                }
            }
            // Lenient parsers end a cut-off file without an error.
            if (!sawElement) b.stop("no XML element");
            else if (depth != 0) b.stop("the file ends inside an element");
        } catch (XmlPullParserException | IOException | RuntimeException e) {
            // RuntimeException: a parser for a compiled resource can throw on a corrupt file.
            b.stop(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return new AppFilter(b);
    }

    /**
     * Wraps the stream of a raw {@code appfilter.xml} so that reading past {@code maxBytes} fails,
     * which {@link #parse} reports as truncated.
     */
    public static InputStream limit(InputStream in, long maxBytes) {
        return new FilterInputStream(in) {
            private long mRead;

            @Override
            public int read() throws IOException {
                int c = super.read();
                if (c >= 0) count(1);
                return c;
            }

            @Override
            public int read(byte[] buf, int off, int len) throws IOException {
                int n = super.read(buf, off, len);
                if (n > 0) count(n);
                return n;
            }

            @Override
            public long skip(long n) throws IOException {
                long skipped = super.skip(n);
                if (skipped > 0) count(skipped);
                return skipped;
            }

            private void count(long n) throws IOException {
                mRead += n;
                if (mRead > maxBytes) throw new IOException("over " + maxBytes + " bytes");
            }
        };
    }

    /**
     * Reads a pack's icon catalogue, {@code drawable.xml}: every {@code <item drawable="…">}, in
     * order and without duplicates. Never throws; stops at an error or at {@code maxEntries}.
     */
    public static List<String> parseCatalog(XmlPullParser parser, int maxEntries) {
        Set<String> names = new LinkedHashSet<>();
        try {
            int type;
            while ((type = parser.next()) != XmlPullParser.END_DOCUMENT
                    && names.size() < maxEntries) {
                if (type == XmlPullParser.START_TAG && "item".equals(parser.getName())) {
                    String name = drawableName(parser.getAttributeValue(null, "drawable"));
                    if (name != null) names.add(name);
                }
            }
        } catch (XmlPullParserException | IOException | RuntimeException e) {
            // Keep what was read.
        }
        return new ArrayList<>(names);
    }

    /**
     * The drawable the pack names for {@code pkg/cls}: its own entry. With {@code packageFallback},
     * which the caller passes when the app has a single launcher activity, also the package's entry
     * when every entry for that package names the same drawable: the app's activity was renamed since
     * the pack was made. Null when the pack has none.
     */
    public String drawableFor(String pkg, String cls, boolean packageFallback) {
        String name = mComponents.get(pkg + "/" + cls);
        if (name != null || !packageFallback) return name;
        name = mPackages.get(pkg);
        return name == null || name.isEmpty() ? null : name;
    }

    /** The prefix of a calendar's day icons, matched as {@link #drawableFor}. Null when none. */
    public String calendarPrefixFor(String pkg, String cls, boolean packageFallback) {
        String prefix = mCalendars.get(pkg + "/" + cls);
        if (prefix != null || !packageFallback) return prefix;
        prefix = mCalendarPackages.get(pkg);
        return prefix == null || prefix.isEmpty() ? null : prefix;
    }

    /** Whether any entry, an item or a calendar, names {@code pkg}. */
    public boolean mentionsPackage(String pkg) {
        return mPackages.containsKey(pkg) || mCalendarPackages.containsKey(pkg);
    }

    /** Whether the pack has a calendar entry for {@code pkg}, so its icon changes every day. */
    public boolean hasCalendar(String pkg) {
        return mCalendarPackages.containsKey(pkg);
    }

    /** Every drawable an item names, in file order, without duplicates. */
    public List<String> drawableNames() {
        return new ArrayList<>(new LinkedHashSet<>(mComponents.values()));
    }

    /** Item entries kept, after malformed ones were skipped. */
    public int size() {
        return mComponents.size();
    }

    public int calendarCount() {
        return mCalendars.size();
    }

    public List<String> backs() {
        return mBacks;
    }

    /** The first mask; the format allows one. */
    public String mask() {
        return mMasks.isEmpty() ? null : mMasks.get(0);
    }

    /** The first upon image; the format allows one. */
    public String upon() {
        return mUpons.isEmpty() ? null : mUpons.get(0);
    }

    /** Scale of an app's icon on a back, 1 when the pack gives none or an unusable one. */
    public float scale() {
        return mScale;
    }

    /** Whether the pack can draw an app it has no icon for: it has at least one back. */
    public boolean hasBackdrop() {
        return !mBacks.isEmpty();
    }

    /** Whether reading stopped early, at an XML error or a limit. */
    public boolean truncated() {
        return mTruncated;
    }

    /** Why reading stopped early, or null. */
    public String problem() {
        return mProblem;
    }

    // ---- The index on disk -----------------------------------------------------------------------

    private static final int CACHE_MAGIC = 0x4F424146; // "OBAF"
    private static final int CACHE_VERSION = 1;

    /**
     * Writes this index for {@link #readFrom}, so a large pack is parsed once per installed version
     * rather than at every launcher start.
     */
    public void writeTo(DataOutputStream out) throws IOException {
        out.writeInt(CACHE_MAGIC);
        out.writeInt(CACHE_VERSION);
        out.writeFloat(mScale);
        out.writeBoolean(mTruncated);
        out.writeUTF(mProblem == null ? "" : mProblem);
        writeList(out, mBacks);
        writeList(out, mMasks);
        writeList(out, mUpons);
        writeMap(out, mComponents);
        writeMap(out, mCalendars);
    }

    /**
     * Reads an index {@link #writeTo} wrote. Every name is checked again and every count is held to
     * {@code limits}; anything else fails, and the caller parses the pack instead.
     */
    public static AppFilter readFrom(DataInputStream in, Limits limits) throws IOException {
        if (in.readInt() != CACHE_MAGIC || in.readInt() != CACHE_VERSION) {
            throw new IOException("not an index of this version");
        }
        Builder b = new Builder();
        b.scale = in.readFloat();
        if (!(b.scale >= MIN_SCALE && b.scale <= MAX_SCALE)) throw new IOException("bad scale");
        b.truncated = in.readBoolean();
        String problem = in.readUTF();
        b.problem = problem.isEmpty() ? null : problem;
        readList(in, b.backs, limits.maxImages);
        readList(in, b.masks, limits.maxImages);
        readList(in, b.upons, limits.maxImages);
        // The file is the launcher's own, in its private cache: it holds only what parse() kept, so
        // reading it checks its structure, not every name again.
        int items = readCount(in, limits.maxEntries);
        for (int i = 0; i < items; i++) {
            b.putChecked(b.components, b.packages, in.readUTF(), in.readUTF());
        }
        int calendars = readCount(in, limits.maxEntries - items);
        for (int i = 0; i < calendars; i++) {
            b.putChecked(b.calendars, b.calendarPackages, in.readUTF(), in.readUTF());
        }
        if (b.components.size() != items || b.calendars.size() != calendars) {
            throw new IOException("bad entries");
        }
        b.entries = items + calendars;
        return new AppFilter(b);
    }

    private static void writeList(DataOutputStream out, List<String> list) throws IOException {
        out.writeInt(list.size());
        for (String s : list) out.writeUTF(s);
    }

    private static void readList(DataInputStream in, List<String> into, int max) throws IOException {
        int n = readCount(in, max);
        for (int i = 0; i < n; i++) {
            String name = drawableName(in.readUTF());
            if (name == null) throw new IOException("bad image name");
            into.add(name);
        }
    }

    private static void writeMap(DataOutputStream out, Map<String, String> map) throws IOException {
        out.writeInt(map.size());
        for (Map.Entry<String, String> e : map.entrySet()) {
            out.writeUTF(e.getKey());
            out.writeUTF(e.getValue());
        }
    }

    private static int readCount(DataInputStream in, int max) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > max) throw new IOException("bad count " + n);
        return n;
    }

    /**
     * {@code pkg/cls} from {@code ComponentInfo{pkg/cls}}, with a class that starts with a dot
     * completed by the package. Null when malformed.
     */
    public static String componentKey(String value) {
        if (value == null || value.length() > MAX_COMPONENT_LENGTH) return null;
        value = value.trim();
        if (!value.startsWith(COMPONENT_PREFIX) || !value.endsWith("}")) return null;
        String inner = value.substring(COMPONENT_PREFIX.length(), value.length() - 1);
        int slash = inner.indexOf('/');
        if (slash <= 0 || slash != inner.lastIndexOf('/') || slash == inner.length() - 1) {
            return null;
        }
        String pkg = inner.substring(0, slash);
        String cls = inner.substring(slash + 1);
        if (cls.startsWith(".")) cls = pkg + cls;
        if (!PACKAGE.matcher(pkg).matches() || !CLASS_NAME.matcher(cls).matches()) return null;
        return pkg + "/" + cls;
    }

    /** {@code value} when it can be a drawable's name in a pack, else null. */
    public static String drawableName(String value) {
        if (value == null) return null;
        value = value.trim();
        if (value.isEmpty() || value.length() > MAX_NAME_LENGTH) return null;
        return DRAWABLE_NAME.matcher(value).matches() ? value : null;
    }

    private static void readImages(XmlPullParser parser, List<String> into, int max) {
        // img1, img2, … in attribute order; only names that can be drawables.
        for (int i = 0; i < parser.getAttributeCount() && into.size() < max; i++) {
            String attr = parser.getAttributeName(i);
            if (attr == null || !attr.startsWith("img")) continue;
            String name = drawableName(parser.getAttributeValue(i));
            if (name != null && !into.contains(name)) into.add(name);
        }
    }

    private static float parseScale(String value) {
        if (value == null) return 1f;
        try {
            float f = Float.parseFloat(value.trim());
            return f >= MIN_SCALE && f <= MAX_SCALE ? f : 1f;
        } catch (NumberFormatException e) {
            return 1f;
        }
    }

    private static final class Builder {
        // Insertion order, so drawableNames() is in file order.
        final Map<String, String> components = new LinkedHashMap<>();
        final Map<String, String> packages = new HashMap<>();
        final Map<String, String> calendars = new HashMap<>();
        final Map<String, String> calendarPackages = new HashMap<>();
        final List<String> backs = new ArrayList<>();
        final List<String> masks = new ArrayList<>();
        final List<String> upons = new ArrayList<>();
        float scale = 1f;
        int entries;
        boolean truncated;
        String problem;

        void addItem(String component, String drawable) {
            entries++;
            String key = componentKey(component);
            String name = drawableName(drawable);
            if (key == null || name == null) return;
            // The first entry for a component wins; packs repeat entries.
            if (components.putIfAbsent(key, name) != null) return;
            addPackage(packages, key, name);
        }

        void addCalendar(String component, String prefix) {
            entries++;
            String key = componentKey(component);
            String name = drawableName(prefix);
            if (key == null || name == null) return;
            if (calendars.putIfAbsent(key, name) != null) return;
            addPackage(calendarPackages, key, name);
        }

        /** An entry from the index file: a key with one slash and a name, both short. */
        void putChecked(Map<String, String> map, Map<String, String> pkgs, String key, String name)
                throws IOException {
            int slash = key.indexOf('/');
            if (slash <= 0 || slash == key.length() - 1 || key.length() > MAX_COMPONENT_LENGTH
                    || name.isEmpty() || name.length() > MAX_NAME_LENGTH || name.indexOf('/') >= 0) {
                throw new IOException("bad entry");
            }
            if (map.putIfAbsent(key, name) == null) addPackage(pkgs, key, name);
        }

        private static void addPackage(Map<String, String> into, String key, String name) {
            String pkg = key.substring(0, key.indexOf('/'));
            String old = into.putIfAbsent(pkg, name);
            if (old != null && !old.equals(name)) into.put(pkg, AMBIGUOUS);
        }

        void stop(String why) {
            truncated = true;
            problem = why;
        }
    }
}
