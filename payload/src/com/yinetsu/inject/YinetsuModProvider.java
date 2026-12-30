package com.yinetsu.inject;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;

/**
 * Injected into the patched target app.
 *
 * The provider is the earliest hook Android gives us: it is created before
 * Application.onCreate(), so the Yinetsu bridge agent is already listening when
 * the target starts, even when it is launched from a deep link or a secondary
 * entry point. It renders nothing, it only wakes the agent up.
 */
public final class YinetsuModProvider extends ContentProvider {
    @Override public boolean onCreate() {
        try {
            ModBootstrap.start(getContext());
        } catch (Throwable ignored) {
        }
        return true;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override public String getType(Uri uri) {
        return null;
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override public int update(Uri uri, ContentValues values, String selection,
                                String[] selectionArgs) {
        return 0;
    }

    /**
     * The real device framework declares update(Uri, ContentValues, String[],
     * String[]). The stub jar used for compiling ships a different shape, so
     * both are implemented and the class stays concrete on every runtime.
     */
    public int update(Uri uri, ContentValues values, String[] selection, String[] selectionArgs) {
        return 0;
    }
}