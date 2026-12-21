package io.github.papilion.musedive.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import io.github.papilion.musedive.core.AppState;
import io.github.papilion.musedive.core.Json;
import io.github.papilion.musedive.phone.PhoneController;
import io.github.papilion.musedive.protocol.MuseBridge;

/**
 * The waiting state, as a foreground service. Running this service IS "armed":
 * the persistent notification is up the whole time Muse may act, with a stop
 * action that disarms immediately. No stealth, no background surprises — the
 * user starts it from the app, the QS tile or a shortcut, and stop blocks at once
 * (AppState flips first, then connections are torn down).
 *
 * <p>Foreground-service types (target 34): declared dataSync|microphone|camera.
 * dataSync covers the long-lived Muse/relay connections; microphone is required
 * to record a voice turn while another app is in front, camera for
 * camera.capture in the same situation. Android refuses a microphone/camera FGS
 * whose runtime permission is not granted, so the type mask passed to
 * startForeground only includes what is actually granted. specialUse was rejected:
 * it needs a declared subtype and store review, and dataSync describes this
 * honestly. Known limit: Android 15 caps dataSync FGS at 6 h per day — after
 * that the user starts waiting again. Stated in ANDROID.md, not hidden.
 *
 * <p>The bridge/controller/relay objects outlive the service (pairing import and
 * the plan test need them while not armed); the service owns their armed
 * lifecycle. Reconnection while armed is the bridge's job.
 */
public final class PilotService extends Service {

    public static final String ACTION_STOP = "io.github.papilion.musedive.STOP";
    private static final String CHANNEL = "waiting";
    private static final int NOTIFICATION_ID = 1;

    private static MuseBridge bridge;
    private static PhoneController controller;
    private static RelayBridge relay;
    private static volatile PilotService instance;
    private static volatile String statusText = "대기 중이 아닙니다.";
    private static volatile boolean connected;

    private PowerManager.WakeLock wakeLock;

    // ------------------------------------------------------------ shared bits

    public static synchronized MuseBridge ensureBridge(Context ctx) {
        Context app = ctx.getApplicationContext();
        if (bridge == null) {
            bridge = new MuseBridge(app, (status, isConnected) -> {
                connected = isConnected;
                if (status != null && !status.isEmpty()) statusText = status;
                PilotService s = instance;
                if (s != null) s.refreshNotification();
            });
            controller = new PhoneController(app, () -> bridge);
            bridge.setCommandHandler(controller);
            relay = new RelayBridge(app);
            relay.setPlanRunner(plan -> controller.handle("phone.run", Json.obj("plan", plan)));
        }
        return bridge;
    }

    public static MuseBridge bridge() { return bridge; }
    public static PhoneController controller() { return controller; }
    public static RelayBridge relay() { return relay; }
    public static String statusText() { return statusText; }
    public static boolean connected() { return connected; }
    public static boolean running() { return instance != null; }

    public static void noteStatus(String s) {
        if (s != null && !s.isEmpty()) statusText = s;
        PilotService svc = instance;
        if (svc != null) svc.refreshNotification();
    }

    /** Prepare and wait. Caller has checked pairing; permissions are the UI's job. */
    public static void start(Context ctx) {
        ensureBridge(ctx);
        Intent i = new Intent(ctx, PilotService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    /** Stop now: disarm first so nothing new can run, then tear down. */
    public static void stop(Context ctx) {
        AppState.setArmed(false);
        PilotService s = instance;
        if (s != null) {
            s.shutdown();
        } else {
            if (relay != null) relay.stopPolling(true);
            if (bridge != null) bridge.disconnect();
            statusText = "멈췄습니다.";
            ctx.stopService(new Intent(ctx, PilotService.class));
        }
    }

    // ---------------------------------------------------------------- service

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            AppState.setArmed(false);
            shutdown();
            return START_NOT_STICKY;
        }
        ensureBridge(this);
        instance = this;
        createChannel();
        startForeground(NOTIFICATION_ID, buildNotification(), fgsTypes());
        AppState.setArmed(true);
        statusText = bridge.isPaired()
                ? "준비 중입니다. Muse에 연결하고 있습니다."
                : "Muse와 페어링되지 않았습니다.";
        // The screen may sleep while waiting; commands still need the CPU.
        // This does not wake the display or unlock anything.
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null && (wakeLock == null || !wakeLock.isHeld())) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "musedive:waiting");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
        if (bridge.isPaired()) bridge.connect();
        relay.startPolling();
        refreshNotification();
        PilotTileService.requestUpdate(this);
        // Not sticky: if the system kills us, waiting does not silently resume.
        return START_NOT_STICKY;
    }

    private void shutdown() {
        AppState.setArmed(false);
        if (relay != null) relay.stopPolling(true);
        if (bridge != null) bridge.disconnect();
        connected = false;
        statusText = "멈췄습니다. Muse는 더 이상 이 폰을 조작할 수 없습니다.";
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        instance = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        PilotTileService.requestUpdate(this);
    }

    @Override public void onDestroy() {
        // System-initiated death must also disarm.
        if (instance == this) {
            AppState.setArmed(false);
            if (relay != null) relay.stopPolling(false);
            if (bridge != null) bridge.disconnect();
            instance = null;
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    /** Only the types whose runtime permission is granted; dataSync always. */
    private int fgsTypes() {
        int types = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        }
        return types;
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null || nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL,
                "MuseDive 대기", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Muse가 이 폰을 조작할 수 있는 동안 계속 표시됩니다.");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private void refreshNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && instance == this) nm.notify(NOTIFICATION_ID, buildNotification());
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, PilotService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String last = AppState.lastCommand;
        String text = statusText + (last == null || last.isEmpty() ? "" : "  ·  " + last);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(dotIcon(connected ? 0xFF31C66B : 0xFFFF5B14))
                .setContentTitle(AppState.isArmed() ? "MuseDive 대기 중" : "MuseDive")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(dotIcon(0xFFF03A2E), "정지", stopPi).build())
                .build();
    }

    /** Small lamp icon drawn in code — no R references, no copied artwork. */
    static Icon dotIcon(int color) {
        Bitmap b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xFF111111);
        c.drawRoundRect(4, 4, 92, 92, 22, 22, p);
        p.setColor(color);
        c.drawCircle(48, 48, 20, p);
        return Icon.createWithBitmap(b);
    }
}
