package app.pora;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.text.SimpleDateFormat;
import java.util.*;
import static app.pora.Models.*;

/** One quiet card per ordinary trip. No alarms, wake locks, boot jobs or background location. */
public final class Alerts extends Service {
    static final int ID=10;
    static final String CHANNEL="stop_board";
    private static final String OFF="app.pora.OFF", RELOAD="app.pora.RELOAD";
    private static Alerts instance;
    private final Handler timer=new Handler(Looper.getMainLooper());
    private final SimpleDateFormat time=new SimpleDateFormat("HH:mm", Locale.ROOT);
    private final Runnable tick=this::redraw;
    private boolean registered;
    private NotificationManager nm;
    private final BroadcastReceiver screen=new BroadcastReceiver() {
        @Override public void onReceive(Context c,Intent intent) {
            if(Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                timer.removeCallbacks(tick);
                Monitor.screenOff();
            } else redraw();
        }
    };
    public static boolean channelAllowed(Context c) {
        NotificationChannel board=c.getSystemService(NotificationManager.class).getNotificationChannel(CHANNEL);
        return board==null || board.getImportance()!=NotificationManager.IMPORTANCE_NONE;
    }
    static boolean running() {return instance!=null;}
    static void invalidate() { if(instance!=null) instance.timer.post(instance.tick); }
    @Override public IBinder onBind(Intent intent) {return null;}
    @Override public void onCreate() {
        super.onCreate();
        instance=this;
        time.setTimeZone(TimeZone.getTimeZone("Europe/Moscow"));
        nm=getSystemService(NotificationManager.class);
        NotificationChannel channel=new NotificationChannel(CHANNEL,"Автобусы на остановке",NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Ближайшие рейсы по обычному маршруту");
        channel.setSound(null,null);
        channel.enableVibration(false);
        nm.createNotificationChannel(channel);
        IntentFilter f=new IntentFilter(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_TIME_CHANGED);
        if(Build.VERSION.SDK_INT>=33) registerReceiver(screen,f,Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(screen,f);
        registered=true;
    }
    private PendingIntent action(String s,int request) {
        return PendingIntent.getService(this, request, new Intent(this,Alerts.class).setAction(s),
                PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
    }
    @Override public int onStartCommand(Intent intent,int flags,int startId) {
        String a=intent==null?null:intent.getAction();
        if(OFF.equals(a) || !Monitor.enabled(this) || Monitor.saved(this)==null || !nm.areNotificationsEnabled() || !channelAllowed(this)) {
            Monitor.enable(this,false);
            shutdown();
            return START_NOT_STICKY;
        }
        try {
            Notification n=makeCard();
            if(Build.VERSION.SDK_INT>=29) startForeground(ID,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else startForeground(ID,n);
        } catch(IllegalStateException | SecurityException blocked) {
            Monitor.enable(this,false);
            shutdown();
            return START_NOT_STICKY;
        }
        if(RELOAD.equals(a)) Monitor.refresh(this,true);
        redraw();
        return START_NOT_STICKY;
    }
    private void redraw() {
        timer.removeCallbacks(tick);
        if(!Monitor.enabled(this) || !nm.areNotificationsEnabled() || !channelAllowed(this) || Monitor.saved(this)==null) {
            Monitor.enable(this,false);
            shutdown();return;
        }
        if(!Monitor.awake(this)) return;
        Monitor.refresh(this,false);
        long now=System.currentTimeMillis();
        long next=Math.max(1000L,Monitor.untilRefresh());
        for(Arrival item:Monitor.arrivals(this)) {
            long left=item.etaMs-now;
            if(left>0) {
                next=Math.min(next,left+100);
                if(item.telemetry==1) next=Math.min(next,(left-1)%60_000L+250L);
            }
        }
        try { nm.notify(ID,makeCard()); } catch(SecurityException denied){Monitor.enable(this,false);shutdown();return;}
        timer.postDelayed(tick,Math.max(1000L,next));
    }
    private String clock(long millis) {return time.format(new Date(millis));}
    private Notification makeCard() {
        Trip trip=Monitor.saved(this);
        long now=System.currentTimeMillis(), stamp=Monitor.updated(this);
        boolean fresh=stamp>0 && now>=stamp && now-stamp<Monitor.PERIOD;
        List<String> rows=new ArrayList<>();
        if(fresh) for (Arrival a:Monitor.arrivals(this)) {
            long left=a.etaMs-now;
            if(left<=0) continue;
            String value;
            if(a.telemetry==1) value=(left<60_000?"меньше минуты":"через "+((left+59_999)/60_000)+" мин")+"  ·  "+clock(a.etaMs);
            else value=clock(a.etaMs)+(a.telemetry==0?"  ·  по расписанию":"  ·  данные табло");
            rows.add(a.line+"    "+value);
            if(rows.size()==5)break;
        }
        String top=trip.from.name+" → "+trip.to.name;
        String status=Monitor.busy() ? "Обновляем…" : fresh?"Данные на "+clock(stamp):"Нет свежих данных";
        if(rows.isEmpty())rows.add(fresh?"Нет ближайших рейсов":status);
        Notification.InboxStyle details=new Notification.InboxStyle().setBigContentTitle(top);
        for(String row:rows) details.addLine(row);
        Intent open=new Intent(this,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_CLEAR_TOP);
        Notification.Builder builder=new Notification.Builder(this,CHANNEL)
            .setSmallIcon(R.drawable.ic_bus).setColor(Color.rgb(22,89,216))
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(PendingIntent.getActivity(this,0,open,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT))
            .setContentTitle(top).setContentText(rows.get(0)).setStyle(details)
            .addAction(new Notification.Action.Builder((android.graphics.drawable.Icon)null,"Обновить",action(RELOAD,1)).build())
            .addAction(new Notification.Action.Builder((android.graphics.drawable.Icon)null,"Отключить",action(OFF,2)).build());
        if(fresh) builder.setSubText(status);
        if(Build.VERSION.SDK_INT>=31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return builder.build();
    }
    private void shutdown() {
        timer.removeCallbacksAndMessages(null);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }
    @Override public void onTimeout(int startId,int type) {shutdown();}
    @Override public void onDestroy() {
        timer.removeCallbacksAndMessages(null);
        if(registered) unregisterReceiver(screen);
        if(instance==this) instance=null;
        super.onDestroy();
    }
}
