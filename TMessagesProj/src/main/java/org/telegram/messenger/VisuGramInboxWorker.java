package org.telegram.messenger;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class VisuGramInboxWorker extends Worker {
    private static final String WORK = "visugram_inbox";
    private static boolean scheduled;
    private static boolean cancelled;

    public VisuGramInboxWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    static void schedule() {
        if (scheduled) return;
        cancelled = false;
        final PeriodicWorkRequest work = new PeriodicWorkRequest.Builder(VisuGramInboxWorker.class, 15, TimeUnit.MINUTES)
                .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build())
                .build();
        try {
            WorkManager.getInstance(ApplicationLoader.applicationContext)
                    .enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, work);
            scheduled = true;
        } catch (RuntimeException error) {
            FileLog.e(error);
        }
    }

    static void cancel() {
        if (cancelled) return;
        try {
            WorkManager.getInstance(ApplicationLoader.applicationContext).cancelUniqueWork(WORK);
            cancelled = true;
            scheduled = false;
        } catch (RuntimeException error) {
            FileLog.e(error);
        }
    }

    @NonNull
    @Override
    public Result doWork() {
        final CountDownLatch done = new CountDownLatch(UserConfig.MAX_ACCOUNT_COUNT);
        AndroidUtilities.runOnUIThread(() -> {
            ApplicationLoader.postInitApplication();
            if (!VisuGramSync.hasEnabledAccounts()) cancel();
            for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
                if (UserConfig.getInstance(account).isClientActivated()) {
                    VisuGramSync.pollInbox(account, done::countDown);
                } else {
                    done.countDown();
                }
            }
        });
        try {
            return done.await(50, TimeUnit.SECONDS) ? Result.success() : Result.retry();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Result.retry();
        }
    }
}
