/*
 * Copyright (C) 2026 The OpenBook Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.openbook.iconpack;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Sizes an icon image may have before the launcher decodes it: a pack's drawable, or a picture a
 * person chose for one app. Both come from outside, so a 20,000-pixel PNG is refused before it is
 * decoded. Plain Java, unit-tested on the JVM in CI.
 */
public final class IconImageLimits {

    /** Largest side of a bitmap drawable in a pack. Packs ship icons of 192 to 512 pixels. */
    public static final int MAX_PACK_SIDE = 1024;
    /** Largest picture file a person may choose for one app. */
    public static final int MAX_PICTURE_BYTES = 8 << 20;
    /** Largest side of that picture. */
    public static final int MAX_PICTURE_SIDE = 8192;
    /** Smallest side of that picture. */
    public static final int MIN_PICTURE_SIDE = 16;
    /** Side of the square PNG the launcher keeps of a chosen picture. */
    public static final int STORED_SIDE = 256;

    private IconImageLimits() {}

    /** Whether a pack's bitmap of {@code width} by {@code height} may be decoded. */
    public static boolean packBitmapOk(int width, int height) {
        return width > 0 && height > 0 && width <= MAX_PACK_SIDE && height <= MAX_PACK_SIDE;
    }

    /** Whether a chosen picture of {@code width} by {@code height} may be decoded. */
    public static boolean pictureOk(int width, int height) {
        return width >= MIN_PICTURE_SIDE && height >= MIN_PICTURE_SIDE
                && width <= MAX_PICTURE_SIDE && height <= MAX_PICTURE_SIDE;
    }

    /**
     * The power-of-two subsample that brings the longer side of a picture to at most twice
     * {@link #STORED_SIDE} without going below it.
     */
    public static int sampleSize(int width, int height) {
        int side = Math.max(width, height);
        int sample = 1;
        while (side / (sample * 2) >= STORED_SIDE * 2) sample *= 2;
        return sample;
    }

    /**
     * Reads all of {@code in}, failing once more than {@code max} bytes arrive, so a picture's size
     * is known before it is decoded.
     */
    public static byte[] readAtMost(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(max, 64 << 10));
        byte[] buf = new byte[16 << 10];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (out.size() + n > max) throw new IOException("over " + max + " bytes");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
