/*
 * Copyright (C) 2026 The OpenBook Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.openbook.iconpack;

import java.util.function.Predicate;

/**
 * Whether a write to {@code /icon_theme} may be applied: all of it or none. A write names the style
 * ({@code value}), how a pack draws the apps it doesn't cover ({@code uncovered}), or both; a write
 * with one bad part changes neither, so a theme's apply that fails leaves nothing half-applied.
 * Plain Java, unit-tested on the JVM in CI.
 */
public final class IconThemeWrite {

    public static final String DEFAULT = "default";
    public static final String MINIMAL = "minimal";
    public static final String PACK_PREFIX = "pack:";
    public static final String BACKDROP = "backdrop";
    public static final String OWN = "own";

    private IconThemeWrite() {}

    /**
     * Whether {@code value} and {@code uncovered}, either of which may be null for "unchanged", can
     * both be applied. A pack must be installed ({@code packInstalled}).
     */
    public static boolean valid(String value, String uncovered, Predicate<String> packInstalled) {
        if (value == null && uncovered == null) return false;
        if (uncovered != null && !uncovered.equals(BACKDROP) && !uncovered.equals(OWN)) return false;
        if (value == null || value.equals(DEFAULT) || value.equals(MINIMAL)) return true;
        if (!value.startsWith(PACK_PREFIX)) return false;
        String pkg = value.substring(PACK_PREFIX.length());
        return !pkg.isEmpty() && packInstalled.test(pkg);
    }
}
