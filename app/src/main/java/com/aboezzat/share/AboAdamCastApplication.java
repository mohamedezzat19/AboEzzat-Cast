package com.aboezzat.share;

import android.app.Application;
import android.util.Log;

/** Captures uncaught failures from every process thread before Android's crash handler runs. */
public final class AboAdamCastApplication extends Application {
    private static final String TAG = "AboAdamGlobalErrors";

    @Override public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                DownloadDiagnostics.recordFailure(
                        getApplicationContext(),
                        "انهيار غير معالج — thread=" + (thread == null ? "unknown" : thread.getName()),
                        error,
                        "تم التقاط الاستثناء العام قبل تسليم الانهيار إلى معالج أندرويد.");
            } catch (Throwable loggingFailure) {
                Log.e(TAG, "Could not persist crash diagnostics", loggingFailure);
            }
            if (previous != null) previous.uncaughtException(thread, error);
        });
    }
}
