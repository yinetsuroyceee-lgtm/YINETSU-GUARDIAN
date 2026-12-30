package com.yinetsu.studio;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/**
 * Same-UID acceptance fixture for the native engine.
 *
 * It intentionally runs in :nativefixture so the first non-root test exercises
 * a real second process without depending on an unrelated installed game.
 */
public final class NativeFixtureService extends Service {
    private volatile int fixtureMarker = 0x59454e49;

    @Override public void onCreate() {
        super.onCreate();
        fixtureMarker = 0x59454e49;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
