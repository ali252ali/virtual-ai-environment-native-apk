package com.virtualai.local;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import androidx.core.app.NotificationCompat;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;

public class LocalLlamaService extends Service {
    private Process process;
    private static final String CHANNEL="virtual_ai_local_ai";
    @Override public void onCreate(){super.onCreate();if(Build.VERSION.SDK_INT>=26){NotificationChannel c=new NotificationChannel(CHANNEL,"Virtual AI background",NotificationManager.IMPORTANCE_LOW);getSystemService(NotificationManager.class).createNotificationChannel(c);}}
    @Override public int onStartCommand(Intent intent,int flags,int startId){String model=intent==null?null:intent.getStringExtra("model");Intent open=getPackageManager().getLaunchIntentForPackage(getPackageName());PendingIntent pi=PendingIntent.getActivity(this,0,open,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);Notification n=new NotificationCompat.Builder(this,CHANNEL).setContentTitle("Virtual AI يعمل بالخلفية").setContentText("النموذج المحلي قيد التشغيل").setSmallIcon(android.R.drawable.stat_notify_sync).setContentIntent(pi).setOngoing(true).build();startForeground(1701,n);if(process==null&&model!=null)new Thread(()->{try{File bin=new File(getFilesDir(),"llama-server");try(InputStream in=getAssets().open("llama-server");OutputStream out=new java.io.FileOutputStream(bin)){byte[] b=new byte[65536];int count;while((count=in.read(b))>0)out.write(b,0,count);}bin.setExecutable(true,true);process=new ProcessBuilder(bin.getAbsolutePath(),"-m",model,"--host","127.0.0.1","--port","8080","-c","2048","--cors-origin","*").redirectErrorStream(true).redirectOutput(new File(getFilesDir(),"llama-server.log")).start();process.waitFor();}catch(Exception ignored){}}).start();return START_STICKY;}
    @Override public void onDestroy(){if(process!=null){process.destroy();process=null;}super.onDestroy();}
    @Override public IBinder onBind(Intent intent){return null;}
}
