/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.pm;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.os.Process;
import android.os.UserHandle;

import com.android.server.pm.pkg.PackageStateInternal;
import com.android.server.pm.pkg.SharedUserApi;

/**
 * Decides what an ordinary app gets to know about the ROM without asking for it.
 *
 * <p>Some apps refuse to work once they see that the phone doesn't run the software of its
 * manufacturer. Android shows every app that is signed like the system to all other apps, and
 * lists the features of the ROM to everybody. Neither is needed: an app that wants to open the
 * camera, a web page or an e-mail says so in its manifest and sees the matching apps then.</p>
 */
final class RomIdentity {
    /** Beginnings of the names of packages that only exist in this ROM. */
    private static final String[] PACKAGE_PREFIXES = {
            "org.lineageos.",
            "lineageos.",
            "com.libremobileos.",
            "org.protonaosp.",
    };

    /** Beginning of the names of the features that only exist in this ROM. */
    private static final String FEATURE_PREFIX = "org.lineageos.";

    private RomIdentity() {}

    /**
     * Tells whether a feature gives away the ROM.
     *
     * @param name name of the feature, as in {@code hasSystemFeature}
     * @return true if the feature only exists in this ROM
     */
    static boolean isRomFeature(@Nullable String name) {
        return name != null && name.startsWith(FEATURE_PREFIX);
    }

    /**
     * Tells whether an app is one of the ROM that others should not see by themselves.
     *
     * @param target the app that is asked about
     * @return true if it came with the ROM and its name only exists there
     */
    private static boolean isRomPackage(@NonNull PackageStateInternal target) {
        if (!target.isSystem()) {
            return false;
        }
        final String name = target.getPackageName();
        for (String prefix : PACKAGE_PREFIXES) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Tells whether an app has nothing to do with the system.
     *
     * @param caller the app that asks, or the group of apps that share its user number
     * @return true if the user installed it, false for apps of the system and unknown callers
     */
    private static boolean isOrdinaryApp(@Nullable Object caller) {
        if (caller instanceof PackageStateInternal) {
            return !((PackageStateInternal) caller).isSystem();
        }
        if (caller instanceof SharedUserApi) {
            for (PackageStateInternal member : ((SharedUserApi) caller).getPackageStates()) {
                if (member.isSystem()) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    /**
     * Tells whether an app of the ROM loses its blanket visibility for an app that asks. It can
     * still be seen if the app that asks has said that it wants to see such apps.
     *
     * @param target the app that is asked about
     * @param caller the app that asks, or the group of apps that share its user number
     * @return true if being signed like the system is no reason to show it
     */
    static boolean isHiddenFrom(@NonNull PackageStateInternal target, @Nullable Object caller) {
        return isRomPackage(target) && isOrdinaryApp(caller);
    }

    /**
     * Same as {@link #isHiddenFrom}, for the apps of the ROM that run as the system itself. The
     * usual rules never hide those, so this looks at the permission to see all apps, too.
     *
     * @param target the app that is asked about
     * @param caller the app that asks, or the group of apps that share its user number
     * @return true if the app that asks should be told that there is no such app
     */
    static boolean isCoreAppHiddenFrom(@NonNull PackageStateInternal target,
            @Nullable Object caller) {
        if (target.getAppId() >= Process.FIRST_APPLICATION_UID || !isHiddenFrom(target, caller)) {
            return false;
        }
        if (caller instanceof PackageStateInternal) {
            return !maySeeAllApps((PackageStateInternal) caller);
        }
        for (PackageStateInternal member : ((SharedUserApi) caller).getPackageStates()) {
            if (maySeeAllApps(member)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Tells whether an app asks for the permission to see all apps.
     *
     * @param app the app
     * @return true if QUERY_ALL_PACKAGES is in its manifest
     */
    private static boolean maySeeAllApps(@NonNull PackageStateInternal app) {
        return app.getPkg() != null && AppsFilterUtils.requestsQueryAllPackages(app.getPkg());
    }

    /**
     * Tells whether a user number belongs to an app that has nothing to do with the system.
     *
     * @param snapshot the state of the installed apps
     * @param uid user number of the app that asks
     * @return true if only apps installed by the user run with it
     */
    static boolean isOrdinaryUid(@NonNull Computer snapshot, int uid) {
        if (UserHandle.getAppId(uid) < Process.FIRST_APPLICATION_UID) {
            return false;
        }
        final String[] names = snapshot.getPackagesForUid(uid);
        if (names == null) {
            // Processes without rights of their own, like the ones that draw web pages
            return true;
        }
        for (String name : names) {
            final PackageStateInternal app = snapshot.getPackageStateInternal(name);
            if (app != null && app.isSystem()) {
                return false;
            }
        }
        return true;
    }
}
