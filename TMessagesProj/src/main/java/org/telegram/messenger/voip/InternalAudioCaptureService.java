package org.telegram.messenger.voip;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;

/**
 * Foreground service that hosts the {@link InternalAudioCaptureManager}.
 *
 * On Android 14+ (API 34) a service declared with
 * {@code android:foregroundServiceType="mediaProjection"} MUST call
 * {@link #startForeground(int, Notification)} before a MediaProjection is
 * created, otherwise a {@link SecurityException} is thrown. Therefore the
 * actual capture is started from
 * {@link #onStartCommand(Intent, int, int)} AFTER startForeground() has
 * returned.
 */
public class InternalAudioCaptureService extends Service {

    private static final String CHANNEL_ID = "internal_audio_capture";
    private static final int NOTIFICATION_ID = 4711;

    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";

    @Override
    public void onCreate() {
        super.onCreate();
        startForegroundInternal();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
            Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            InternalAudioCaptureManager.getInstance().startCapture(resultCode, data);
        }
        return START_NOT_STICKY;
    }

    private void startForegroundInternal() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID,
                        "Internal audio capture",
                        NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(channel);
            }
        }

        Notification notification;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notification = new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle("Audio capture active")
                    .setSmallIcon(R.drawable.ic_call)
                    .setOngoing(true)
                    .build();
        } else {
            notification = new Notification.Builder(this)
                    .setContentTitle("Audio capture active")
                    .setSmallIcon(R.drawable.ic_call)
                    .setOngoing(true)
                    .build();
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }

        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("InternalAudioCaptureService: started foreground");
        }
    }

    @Override
    public void onDestroy() {
        InternalAudioCaptureManager.getInstance().stopCapture();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}