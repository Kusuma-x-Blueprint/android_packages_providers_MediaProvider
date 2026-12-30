/*
 * Copyright (C) 2026 Pelita
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.providers.media;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.MediaStore.MediaColumns;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Manages per-package Limited Storage Access grants (folders, files, and images)
 * stored in MediaProvider's external database.
 */
public final class StorageGrants {
    private static final String TAG = "StorageGrants";

    public static final String TABLE_NAME = "storage_grants";
    public static final String COL_ID = "_id";
    public static final String COL_OWNER_PACKAGE_NAME = "owner_package_name";
    public static final String COL_PACKAGE_USER_ID = "package_user_id";
    public static final String COL_GRANT_TYPE = "grant_type";
    public static final String COL_FILE_PATH = "file_path";
    public static final String COL_DISPLAY_NAME = "display_name";

    public static final int GRANT_TYPE_FOLDER = 0;
    public static final int GRANT_TYPE_FILE = 1;
    public static final int GRANT_TYPE_IMAGE = 2;

    public static final String SETTING_LIMITED_STORAGE_PACKAGES =
            "limited_storage_access_packages";

    public static final String CALL_GET_GRANTS = "limited_storage_get_grants";
    public static final String CALL_ADD_GRANT = "limited_storage_add_grant";
    public static final String CALL_REMOVE_GRANT = "limited_storage_remove_grant";
    public static final String CALL_CLEAR_GRANTS = "limited_storage_clear_grants";

    public static final String EXTRA_PACKAGE_NAME = "package_name";
    public static final String EXTRA_USER_ID = "user_id";
    public static final String EXTRA_GRANT_TYPE = "grant_type";
    public static final String EXTRA_URI = "uri";
    public static final String EXTRA_PATH = "path";
    public static final String EXTRA_PATHS = "paths";
    public static final String EXTRA_DISPLAY_NAMES = "display_names";
    public static final String EXTRA_TYPES = "types";
    public static final String EXTRA_SUCCESS = "success";

    private static final String EXTERNAL_STORAGE_AUTHORITY =
            "com.android.externalstorage.documents";

    public static final class GrantEntry {
        public final int grantType;
        public final String filePath;
        public final String displayName;

        GrantEntry(int grantType, @NonNull String filePath, @NonNull String displayName) {
            this.grantType = grantType;
            this.filePath = filePath;
            this.displayName = displayName;
        }
    }

    private final Context mContext;
    private final DatabaseHelper mExternalDatabase;
    private final int mUserId;

    private final Object mLock = new Object();
    private volatile boolean mTableEnsured = false;
    private ArraySet<String> mEnabledPackages = null;
    private ArraySet<String> mRelaxedGroupPackages = null;
    private final ArrayMap<String, List<GrantEntry>> mGrantsCache = new ArrayMap<>();
    private final ArrayMap<String, Boolean> mRelaxedWriteCache = new ArrayMap<>();

    public StorageGrants(@NonNull Context context, @NonNull DatabaseHelper externalDatabase,
            int userId) {
        mContext = context;
        mExternalDatabase = externalDatabase;
        mUserId = userId;

        final ContentResolver cr = context.getContentResolver();
        final Uri uri = Settings.Secure.getUriFor(SETTING_LIMITED_STORAGE_PACKAGES);
        cr.registerContentObserver(uri, false,
                new ContentObserver(new Handler(Looper.getMainLooper())) {
                    @Override
                    public void onChange(boolean selfChange) {
                        invalidateEnabledCache();
                    }
                });
    }

    public void invalidateEnabledCache() {
        synchronized (mLock) {
            mEnabledPackages = null;
            mRelaxedGroupPackages = null;
            mRelaxedWriteCache.clear();
        }
    }

    private void ensureTable(@NonNull SQLiteDatabase db) {
        if (mTableEnsured) {
            return;
        }
        synchronized (mLock) {
            if (mTableEnsured) {
                return;
            }
            db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
                    + COL_ID + " INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + COL_OWNER_PACKAGE_NAME + " TEXT NOT NULL, "
                    + COL_PACKAGE_USER_ID + " INTEGER NOT NULL, "
                    + COL_GRANT_TYPE + " INTEGER NOT NULL, "
                    + COL_FILE_PATH + " TEXT NOT NULL, "
                    + COL_DISPLAY_NAME + " TEXT NOT NULL, "
                    + "UNIQUE(" + COL_OWNER_PACKAGE_NAME + ", "
                    + COL_PACKAGE_USER_ID + ", " + COL_FILE_PATH + ") ON CONFLICT REPLACE)");
            mTableEnsured = true;
        }
    }

    public boolean isLimitedStorageEnabled(@Nullable String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            return false;
        }
        ensureEnabledCacheLoaded();
        synchronized (mLock) {
            return mEnabledPackages != null && mEnabledPackages.contains(packageName);
        }
    }

    private void ensureEnabledCacheLoaded() {
        synchronized (mLock) {
            if (mEnabledPackages != null) {
                return;
            }
        }
        final ArraySet<String> loaded = new ArraySet<>();
        final ArraySet<String> relaxedGroups = new ArraySet<>();
        final long token = Binder.clearCallingIdentity();
        try {
            final String raw = Settings.Secure.getString(
                    mContext.getContentResolver(), SETTING_LIMITED_STORAGE_PACKAGES);
            if (!TextUtils.isEmpty(raw)) {
                for (String entry : raw.split(":")) {
                    if (TextUtils.isEmpty(entry)) continue;
                    final int pipe = entry.indexOf('|');
                    if (pipe < 0) {
                        loaded.add(entry);
                        relaxedGroups.add(entry);
                    } else {
                        final String pkg = entry.substring(0, pipe);
                        final String group = entry.substring(pipe + 1);
                        if (!TextUtils.isEmpty(pkg)) {
                            loaded.add(pkg);
                            if ("all_files".equals(group) || "storage".equals(group)) {
                                relaxedGroups.add(pkg);
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to read limited storage packages", e);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
        synchronized (mLock) {
            mEnabledPackages = loaded;
            mRelaxedGroupPackages = relaxedGroups;
        }
    }

    public boolean hasRelaxedWriteAccess(@Nullable String packageName) {
        if (!isLimitedStorageEnabled(packageName)) {
            return false;
        }
        synchronized (mLock) {
            if (mRelaxedGroupPackages == null || !mRelaxedGroupPackages.contains(packageName)) {
                return false;
            }
            final Boolean cached = mRelaxedWriteCache.get(packageName);
            if (cached != null) {
                return cached;
            }
        }
        boolean relaxed = false;
        final long token = Binder.clearCallingIdentity();
        try {
            final PackageInfo pi = mContext.getPackageManager().getPackageInfo(
                    packageName, PackageManager.GET_PERMISSIONS);
            if (pi != null && pi.requestedPermissions != null) {
                final ApplicationInfo ai = pi.applicationInfo;
                final boolean isLegacyTarget = ai != null
                        && ai.targetSdkVersion <= Build.VERSION_CODES.Q;
                for (String perm : pi.requestedPermissions) {
                    if (Manifest.permission.MANAGE_EXTERNAL_STORAGE.equals(perm)) {
                        relaxed = true;
                        break;
                    }
                    if (isLegacyTarget
                            && Manifest.permission.WRITE_EXTERNAL_STORAGE.equals(perm)) {
                        relaxed = true;
                        break;
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to inspect permissions for " + packageName, e);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
        synchronized (mLock) {
            mRelaxedWriteCache.put(packageName, relaxed);
        }
        return relaxed;
    }

    @NonNull
    public List<GrantEntry> getGrantsForPackage(@Nullable String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            return Collections.emptyList();
        }
        synchronized (mLock) {
            final List<GrantEntry> cached = mGrantsCache.get(packageName);
            if (cached != null) {
                return cached;
            }
        }
        final List<GrantEntry> loaded = loadGrantsFromDb(packageName, mUserId);
        synchronized (mLock) {
            mGrantsCache.put(packageName, loaded);
        }
        return loaded;
    }

    @NonNull
    private List<GrantEntry> loadGrantsFromDb(@NonNull String packageName, int userId) {
        return mExternalDatabase.runWithoutTransaction((db) -> {
            ensureTable(db);
            final List<GrantEntry> list = new ArrayList<>();
            try (Cursor c = db.query(
                    TABLE_NAME,
                    new String[] { COL_GRANT_TYPE, COL_FILE_PATH, COL_DISPLAY_NAME },
                    COL_OWNER_PACKAGE_NAME + " = ? AND " + COL_PACKAGE_USER_ID + " = ?",
                    new String[] { packageName, String.valueOf(userId) },
                    null, null, COL_GRANT_TYPE + " ASC, " + COL_ID + " ASC")) {
                while (c.moveToNext()) {
                    list.add(new GrantEntry(c.getInt(0), c.getString(1), c.getString(2)));
                }
            }
            return list;
        });
    }

    public boolean isPathGranted(@Nullable String packageName, @Nullable String filePath) {
        if (TextUtils.isEmpty(filePath) || !isLimitedStorageEnabled(packageName)) {
            return false;
        }
        final String normalized = normalizePath(filePath);
        if (isRestrictedAndroidSubdir(normalized)) {
            return false;
        }
        final List<GrantEntry> grants = getGrantsForPackage(packageName);
        for (int i = 0; i < grants.size(); i++) {
            final GrantEntry entry = grants.get(i);
            if (entry.grantType == GRANT_TYPE_FOLDER) {
                if (normalized.equals(entry.filePath)
                        || normalized.startsWith(entry.filePath + "/")) {
                    return true;
                }
            } else {
                if (normalized.equals(entry.filePath)) {
                    return true;
                }
            }
        }
        return false;
    }

    @NonNull
    public List<String> getChildNamesForParentDir(@Nullable String packageName,
            @Nullable String dirPath) {
        if (TextUtils.isEmpty(dirPath) || !isLimitedStorageEnabled(packageName)) {
            return Collections.emptyList();
        }
        final String normalizedDir = normalizePath(dirPath);
        final String prefix = normalizedDir + "/";
        final List<GrantEntry> grants = getGrantsForPackage(packageName);
        if (grants.isEmpty()) {
            return Collections.emptyList();
        }
        final ArraySet<String> children = new ArraySet<>();
        for (int i = 0; i < grants.size(); i++) {
            final String grantPath = grants.get(i).filePath;
            if (grantPath.startsWith(prefix)) {
                final String remainder = grantPath.substring(prefix.length());
                final int slash = remainder.indexOf('/');
                final String childName = slash >= 0 ? remainder.substring(0, slash) : remainder;
                if (!TextUtils.isEmpty(childName)) {
                    children.add(childName);
                }
            }
        }
        return new ArrayList<>(children);
    }

    @Nullable
    public String buildSqlWhereClause(@Nullable String packageName) {
        if (!isLimitedStorageEnabled(packageName)) {
            return null;
        }
        final List<GrantEntry> grants = getGrantsForPackage(packageName);
        if (grants.isEmpty()) {
            return null;
        }
        final ArrayList<String> clauses = new ArrayList<>(grants.size());
        for (int i = 0; i < grants.size(); i++) {
            final GrantEntry entry = grants.get(i);
            final String escapedExact = DatabaseUtils.sqlEscapeString(entry.filePath);
            if (entry.grantType == GRANT_TYPE_FOLDER) {
                final String escapedLike = DatabaseUtils.sqlEscapeString(
                        com.android.providers.media.util.DatabaseUtils.escapeForLike(entry.filePath)
                                + "/%");
                clauses.add("(" + MediaColumns.DATA + " = " + escapedExact
                        + " OR " + MediaColumns.DATA + " LIKE " + escapedLike + " ESCAPE '\\')");
            } else {
                clauses.add(MediaColumns.DATA + " = " + escapedExact);
            }
        }
        return "(" + TextUtils.join(" OR ", clauses) + ")";
    }

    public boolean isSupportedCall(@NonNull String method) {
        return CALL_GET_GRANTS.equals(method)
                || CALL_ADD_GRANT.equals(method)
                || CALL_REMOVE_GRANT.equals(method)
                || CALL_CLEAR_GRANTS.equals(method);
    }

    @NonNull
    public Bundle handleCall(@NonNull String method, @Nullable Bundle extras) {
        enforceCallerAllowed();
        final Bundle result = new Bundle();
        if (extras == null) {
            result.putBoolean(EXTRA_SUCCESS, false);
            return result;
        }
        final String packageName = extras.getString(EXTRA_PACKAGE_NAME);
        final int userId = extras.getInt(EXTRA_USER_ID, mUserId);
        if (TextUtils.isEmpty(packageName)) {
            result.putBoolean(EXTRA_SUCCESS, false);
            return result;
        }

        switch (method) {
            case CALL_GET_GRANTS: {
                final List<GrantEntry> grants = loadGrantsFromDb(packageName, userId);
                final ArrayList<String> paths = new ArrayList<>(grants.size());
                final ArrayList<String> displayNames = new ArrayList<>(grants.size());
                final int[] types = new int[grants.size()];
                for (int i = 0; i < grants.size(); i++) {
                    final GrantEntry e = grants.get(i);
                    paths.add(e.filePath);
                    displayNames.add(e.displayName);
                    types[i] = e.grantType;
                }
                result.putStringArrayList(EXTRA_PATHS, paths);
                result.putStringArrayList(EXTRA_DISPLAY_NAMES, displayNames);
                result.putIntArray(EXTRA_TYPES, types);
                result.putBoolean(EXTRA_SUCCESS, true);
                return result;
            }
            case CALL_ADD_GRANT: {
                final int grantType = extras.getInt(EXTRA_GRANT_TYPE, GRANT_TYPE_FILE);
                final Uri uri = extras.getParcelable(EXTRA_URI);
                String path = extras.getString(EXTRA_PATH);
                if (TextUtils.isEmpty(path) && uri != null) {
                    path = resolveUriToPath(uri, userId, grantType == GRANT_TYPE_FOLDER);
                }
                if (TextUtils.isEmpty(path)) {
                    result.putBoolean(EXTRA_SUCCESS, false);
                    return result;
                }
                final String normalized = normalizePath(path);
                if (isRestrictedAndroidSubdir(normalized)) {
                    result.putBoolean(EXTRA_SUCCESS, false);
                    return result;
                }
                final String displayName = buildDisplayPath(normalized, userId);
                addGrantInternal(packageName, userId, grantType, normalized, displayName);
                result.putString(EXTRA_PATH, normalized);
                result.putBoolean(EXTRA_SUCCESS, true);
                return result;
            }
            case CALL_REMOVE_GRANT: {
                final String path = extras.getString(EXTRA_PATH);
                if (TextUtils.isEmpty(path)) {
                    result.putBoolean(EXTRA_SUCCESS, false);
                    return result;
                }
                removeGrantInternal(packageName, userId, normalizePath(path));
                result.putBoolean(EXTRA_SUCCESS, true);
                return result;
            }
            case CALL_CLEAR_GRANTS: {
                removeAllGrantsForPackages(new String[] { packageName }, userId);
                result.putBoolean(EXTRA_SUCCESS, true);
                return result;
            }
            default:
                result.putBoolean(EXTRA_SUCCESS, false);
                return result;
        }
    }

    private void enforceCallerAllowed() {
        final int callingUid = Binder.getCallingUid();
        if (callingUid == Process.SYSTEM_UID || callingUid == Process.myUid()) {
            return;
        }
        if (mContext.checkCallingPermission(Manifest.permission.GRANT_RUNTIME_PERMISSIONS)
                == PackageManager.PERMISSION_GRANTED
                || mContext.checkCallingPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                == PackageManager.PERMISSION_GRANTED) {
            return;
        }
        throw new SecurityException("Caller uid " + callingUid
                + " is not allowed to manage limited storage access grants");
    }

    private void addGrantInternal(@NonNull String packageName, int userId, int grantType,
            @NonNull String normalizedPath, @NonNull String displayName) {
        mExternalDatabase.runWithTransaction((db) -> {
            ensureTable(db);
            final ContentValues cv = new ContentValues(5);
            cv.put(COL_OWNER_PACKAGE_NAME, packageName);
            cv.put(COL_PACKAGE_USER_ID, userId);
            cv.put(COL_GRANT_TYPE, grantType);
            cv.put(COL_FILE_PATH, normalizedPath);
            cv.put(COL_DISPLAY_NAME, displayName);
            db.insertWithOnConflict(TABLE_NAME, null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            return null;
        });
        synchronized (mLock) {
            mGrantsCache.remove(packageName);
        }
    }

    private void removeGrantInternal(@NonNull String packageName, int userId,
            @NonNull String normalizedPath) {
        mExternalDatabase.runWithTransaction((db) -> {
            ensureTable(db);
            db.delete(TABLE_NAME,
                    COL_OWNER_PACKAGE_NAME + " = ? AND " + COL_PACKAGE_USER_ID + " = ? AND "
                            + COL_FILE_PATH + " = ?",
                    new String[] { packageName, String.valueOf(userId), normalizedPath });
            return null;
        });
        synchronized (mLock) {
            mGrantsCache.remove(packageName);
        }
    }

    public void removeAllGrantsForPackages(@Nullable String[] packages, int userId) {
        if (packages == null || packages.length == 0) {
            return;
        }
        mExternalDatabase.runWithTransaction((db) -> {
            ensureTable(db);
            for (String pkg : packages) {
                if (!TextUtils.isEmpty(pkg)) {
                    db.delete(TABLE_NAME,
                            COL_OWNER_PACKAGE_NAME + " = ? AND " + COL_PACKAGE_USER_ID + " = ?",
                            new String[] { pkg, String.valueOf(userId) });
                }
            }
            return null;
        });
        synchronized (mLock) {
            for (String pkg : packages) {
                mGrantsCache.remove(pkg);
                mRelaxedWriteCache.remove(pkg);
            }
        }
    }

    @Nullable
    private String resolveUriToPath(@NonNull Uri uri, int userId, boolean isTree) {
        final String authority = uri.getAuthority();
        if (EXTERNAL_STORAGE_AUTHORITY.equals(authority)) {
            final String docId = isTree
                    ? DocumentsContract.getTreeDocumentId(uri)
                    : DocumentsContract.getDocumentId(uri);
            if (TextUtils.isEmpty(docId)) {
                return null;
            }
            final int colon = docId.indexOf(':');
            if (colon < 0) {
                return null;
            }
            final String vol = docId.substring(0, colon);
            final String rel = docId.substring(colon + 1);
            final String base;
            if ("primary".equals(vol)) {
                base = "/storage/emulated/" + userId;
            } else {
                base = "/storage/" + vol;
            }
            return TextUtils.isEmpty(rel) ? base : base + "/" + rel;
        }
        if (MediaStore.AUTHORITY.equals(authority)
                || "com.android.providers.media.documents".equals(authority)) {
            final String uriPath = uri.getPath();
            if (MediaStore.AUTHORITY.equals(authority)
                    && uriPath != null
                    && (uriPath.contains("/picker/") || uriPath.contains("/picker_get_content/"))) {
                final String lastSegment = uri.getLastPathSegment();
                if (!TextUtils.isEmpty(lastSegment)) {
                    try {
                        final long mediaId = Long.parseLong(lastSegment);
                        final String realPath = mExternalDatabase.runWithoutTransaction((db) -> {
                            try (Cursor c = db.query(
                                    "files",
                                    new String[] { MediaColumns.DATA },
                                    MediaColumns._ID + " = ?",
                                    new String[] { String.valueOf(mediaId) },
                                    null, null, null)) {
                                if (c.moveToFirst()) {
                                    return c.getString(0);
                                }
                            }
                            return null;
                        });
                        if (!TextUtils.isEmpty(realPath)) {
                            return realPath;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            final long token = Binder.clearCallingIdentity();
            try (Cursor c = mContext.getContentResolver().query(
                    uri, new String[] { MediaColumns.DATA }, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    return c.getString(0);
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to resolve media URI " + uri, e);
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }
        return null;
    }

    @NonNull
    private static String normalizePath(@NonNull String path) {
        String p = new File(path).getPath();
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    @NonNull
    private static String buildDisplayPath(@NonNull String normalizedPath, int userId) {
        final String primaryPrefix = "/storage/emulated/" + userId + "/";
        if (normalizedPath.startsWith(primaryPrefix)) {
            return normalizedPath.substring(primaryPrefix.length());
        }
        if (normalizedPath.equals("/storage/emulated/" + userId)) {
            return "Internal storage";
        }
        if (normalizedPath.startsWith("/storage/")) {
            return normalizedPath.substring("/storage/".length());
        }
        return normalizedPath;
    }

    private static boolean isRestrictedAndroidSubdir(@NonNull String normalizedPath) {
        final String lower = normalizedPath.toLowerCase(Locale.ROOT);
        return lower.contains("/android/data") || lower.contains("/android/obb");
    }
}
