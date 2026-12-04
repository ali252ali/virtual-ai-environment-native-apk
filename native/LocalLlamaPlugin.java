package com.virtualai.local;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.webkit.WebView;
import android.database.Cursor;
import android.content.Intent;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Base64;
import androidx.activity.result.ActivityResult;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.*;
import java.util.regex.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

@CapacitorPlugin(name="LocalLlama")
public class LocalLlamaPlugin extends Plugin {
    private Process serverProcess;
    private File modelFile;
    private PluginCall pendingExport;
    private File pendingZipExport;
    private static final String PREFS="va_native_settings";
    private static final String KEY_ALIAS="virtual_ai_api_key";
    private static final long SHELL_TASK_TTL_MS=10*60*1000L;
    private final ConcurrentHashMap<String,ShellJob> shellJobs=new ConcurrentHashMap<>();
    private static final class ShellJob {
        final String taskId;
        final Process process;
        final StringBuilder output=new StringBuilder();
        volatile Integer exitCode=null;
        volatile boolean done=false;
        final long startedAt=System.currentTimeMillis();
        ShellJob(String taskId,Process process){this.taskId=taskId;this.process=process;}
        synchronized String snapshot(){return output.toString();}
        synchronized void append(String text){output.append(text);if(output.length()>1024*1024)output.delete(0,output.length()-1024*1024);}
    }
    private void cleanupShellJobs(){long cutoff=System.currentTimeMillis()-SHELL_TASK_TTL_MS;for(Map.Entry<String,ShellJob> e:shellJobs.entrySet()){ShellJob j=e.getValue();if(j.done&&j.startedAt<cutoff)shellJobs.remove(e.getKey(),j);}}


    @PluginMethod public void chooseAndStart(PluginCall call) {
        Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT); i.addCategory(Intent.CATEGORY_OPENABLE); i.setType("application/octet-stream");
        startActivityForResult(call,i,"modelChosen");
    }
    @ActivityCallback private void modelChosen(PluginCall call, ActivityResult result) {
        if(call==null)return;
        if(result.getResultCode()!=Activity.RESULT_OK||result.getData()==null||result.getData().getData()==null){call.reject("لم يتم اختيار ملف");return;}
        Uri uri=result.getData().getData();
        new Thread(()->{
            File target=new File(getContext().getFilesDir(),"selected-model.gguf");
            try(InputStream in=getContext().getContentResolver().openInputStream(uri);FileOutputStream out=new FileOutputStream(target)){
                if(in==null)throw new IOException("تعذر قراءة الملف");byte[] b=new byte[1024*1024];int n;while((n=in.read(b))>0)out.write(b,0,n);
                if(target.length()<1024*1024)throw new IOException("حجم النموذج صغير جداً");
                try(FileInputStream check=new FileInputStream(target)){byte[] m=new byte[4];if(check.read(m)!=4||m[0]!='G'||m[1]!='G'||m[2]!='U'||m[3]!='F')throw new IOException("الملف ليس GGUF");}
                modelFile=target;startServer();waitForServer();JSObject d=new JSObject();d.put("model",target.getName());d.put("endpoint","http://127.0.0.1:8080/v1");getBridge().executeOnMainThread(()->call.resolve(d));
            }catch(Exception e){stopServerInternal();String msg="تعذر تشغيل النموذج: "+e.getMessage();getBridge().executeOnMainThread(()->call.reject(msg,e));}
        },"local-llama-start").start();
    }
    private synchronized void startServer() throws Exception {
        stopServerInternal();
        File bin=new File(getContext().getApplicationInfo().nativeLibraryDir,"libllama-server.so");
        if(!bin.exists()||!bin.canExecute())throw new IOException("محرك Native غير مستخرج أو غير قابل للتنفيذ: "+bin.getAbsolutePath());
        File log=new File(getContext().getFilesDir(),"llama-server.log");
        serverProcess=new ProcessBuilder(bin.getAbsolutePath(),"-m",modelFile.getAbsolutePath(),"--host","127.0.0.1","--port","8080","-c","2048","--cors-origin","*").redirectErrorStream(true).redirectOutput(log).start();
    }
    private void waitForServer() throws Exception {long end=System.currentTimeMillis()+120000;Exception last=null;while(System.currentTimeMillis()<end){try{HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:8080/health").openConnection();c.setConnectTimeout(700);c.setReadTimeout(700);int code=c.getResponseCode();c.disconnect();if(code==200)return;}catch(Exception e){last=e;}Thread.sleep(500);}stopServerInternal();throw new IOException("لم يصبح محرك Native جاهزاً خلال 120 ثانية"+(last==null?"":" — "+last.getMessage()));}
    @PluginMethod public void stop(PluginCall call){stopServerInternal();JSObject d=new JSObject();d.put("stopped",true);call.resolve(d);}
    @PluginMethod public void captureScreen(PluginCall call){
        getBridge().executeOnMainThread(() -> {
            try {
                WebView webView=getBridge().getWebView();
                if(webView==null||webView.getWidth()<=0||webView.getHeight()<=0)throw new IOException("WebView الحالية غير جاهزة أو بلا أبعاد");
                Bitmap bitmap=Bitmap.createBitmap(webView.getWidth(),webView.getHeight(),Bitmap.Config.ARGB_8888);
                Canvas canvas=new Canvas(bitmap); webView.draw(canvas);
                ByteArrayOutputStream out=new ByteArrayOutputStream();
                if(!bitmap.compress(Bitmap.CompressFormat.PNG,100,out))throw new IOException("تعذر ضغط لقطة WebView إلى PNG");
                bitmap.recycle(); JSObject d=new JSObject(); d.put("mime","image/png"); d.put("base64",Base64.encodeToString(out.toByteArray(),Base64.NO_WRAP)); d.put("scope","current WebView only"); call.resolve(d);
            }catch(Exception e){call.reject("تعذر التقاط WebView الحالية فقط: "+e.getMessage(),e);}
        });
    }
    private AgentBrowser agentBrowser(){android.app.Activity a=getActivity();return AgentBrowser.get(a==null?getContext():a);}
    private void browserResult(PluginCall call,String json){
        try{
            org.json.JSONObject o=new org.json.JSONObject(json);
            JSObject d=new JSObject();
            java.util.Iterator<String> keys=o.keys();
            while(keys.hasNext()){String k=keys.next();d.put(k,o.get(k));}
            call.resolve(d);
        }catch(Exception e){call.reject("أعاد المتصفح نتيجة غير صالحة: "+e.getMessage(),e);}
    }
    private AgentBrowser.Callback browserCallback(PluginCall call){return new AgentBrowser.Callback(){
        @Override public void success(String json){getBridge().executeOnMainThread(()->browserResult(call,json));}
        @Override public void failure(String message){getBridge().executeOnMainThread(()->call.reject(message==null?"فشل المتصفح الداخلي":message));}
    };}
    @PluginMethod public void agentBrowserNavigate(PluginCall call){
        String url=call.getString("url","").trim();if(url.isEmpty()){call.reject("أدخل رابطاً للمتصفح الداخلي");return;}
        getBridge().executeOnMainThread(()->agentBrowser().navigate(url,browserCallback(call)));
    }
    @PluginMethod public void agentBrowserRead(PluginCall call){getBridge().executeOnMainThread(()->agentBrowser().read(browserCallback(call)));}
    @PluginMethod public void agentBrowserClick(PluginCall call){
        String selector=call.getString("selector","").trim(),text=call.getString("text","").trim();
        if(selector.isEmpty()&&text.isEmpty()){call.reject("حدد selector أو نص العنصر للنقر");return;}
        getBridge().executeOnMainThread(()->agentBrowser().click(selector,text,browserCallback(call)));
    }
    @PluginMethod public void agentBrowserFill(PluginCall call){
        String selector=call.getString("selector","").trim();if(selector.isEmpty()){call.reject("حدد selector لحقل الإدخال");return;}
        getBridge().executeOnMainThread(()->agentBrowser().fill(selector,call.getString("value",""),browserCallback(call)));
    }
    @PluginMethod public void agentBrowserBack(PluginCall call){getBridge().executeOnMainThread(()->agentBrowser().back(browserCallback(call)));}
    @PluginMethod public void agentBrowserScreenshot(PluginCall call){getBridge().executeOnMainThread(()->agentBrowser().screenshot(browserCallback(call)));}
    @PluginMethod public void agentBrowserRequestUser(PluginCall call){
        String url=call.getString("url","").trim();if(url.isEmpty()){call.reject("أدخل رابطاً لطلب تدخل المستخدم");return;}
        Activity a=getActivity();if(a==null){call.reject("لا يوجد نشاط Android لعرض المتصفح عند طلب المستخدم");return;}
        getBridge().executeOnMainThread(()->agentBrowser().requestUser(a,url,browserCallback(call)));
    }
    /** Compatibility methods retained for the original APK's agent API names. */
    @PluginMethod public void startAgentBrowserNavigation(PluginCall call){agentBrowserNavigate(call);}
    @PluginMethod public void runAgentBrowserScript(PluginCall call){
        String script=call.getString("script",call.getString("javascript",""));
        getBridge().executeOnMainThread(()->agentBrowser().runScript(script,browserCallback(call)));
    }
    @PluginMethod public void browserHandler(PluginCall call){
        String action=call.getString("action",call.getString("op","")).trim().toLowerCase(Locale.ROOT);
        switch(action){
            case "navigate": case "open": startAgentBrowserNavigation(call); break;
            case "read": case "extract": agentBrowserRead(call); break;
            case "click": agentBrowserClick(call); break;
            case "fill": agentBrowserFill(call); break;
            case "back": agentBrowserBack(call); break;
            case "screenshot": case "capture": agentBrowserScreenshot(call); break;
            case "script": case "javascript": runAgentBrowserScript(call); break;
            default: call.reject("عملية متصفح غير معروفة: "+action);
        }
    }
    private synchronized void stopServerInternal(){if(serverProcess!=null){serverProcess.destroy();serverProcess=null;}}
    @Override public void handleOnDestroy(){for(ShellJob job:shellJobs.values()){if(!job.done)job.process.destroy();}shellJobs.clear();stopServerInternal();super.handleOnDestroy();}

    @PluginMethod public void dispatchExpoBuild(PluginCall call){
        String repo=call.getString("repo","").trim();String token=call.getString("token","").trim();
        if(!repo.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")){call.reject("اكتب المستودع بصيغة owner/repository");return;}
        if(token.isEmpty()){call.reject("أدخل GitHub token من الإعدادات");return;}
        new Thread(()->{HttpURLConnection c=null;try{
            URL u=new URL("https://api.github.com/repos/"+repo+"/actions/workflows/build-expo-apk.yml/dispatches");c=(HttpURLConnection)u.openConnection();c.setRequestMethod("POST");c.setConnectTimeout(15000);c.setReadTimeout(15000);c.setDoOutput(true);c.setRequestProperty("Authorization","Bearer "+token);c.setRequestProperty("Accept","application/vnd.github+json");c.setRequestProperty("X-GitHub-Api-Version","2022-11-28");c.setRequestProperty("Content-Type","application/json");byte[] body="{\"ref\":\"main\"}".getBytes(StandardCharsets.UTF_8);try(OutputStream out=c.getOutputStream()){out.write(body);}int code=c.getResponseCode();if(code!=200&&code!=204){InputStream in=c.getErrorStream();String msg=in==null?"":new String(in.readAllBytes(),StandardCharsets.UTF_8);throw new IOException("GitHub HTTP "+code+" "+msg);}JSObject d=new JSObject();d.put("dispatched",true);d.put("repo",repo);getBridge().executeOnMainThread(()->call.resolve(d));
        }catch(Exception e){getBridge().executeOnMainThread(()->call.reject("تعذر بدء بناء Expo: "+e.getMessage()));}finally{if(c!=null)c.disconnect();}}).start();
    }
    @PluginMethod public void githubRequest(PluginCall call){String token=call.getString("token","").trim(),path=call.getString("path","/user");String method=call.getString("method","GET").toUpperCase(Locale.ROOT),body=call.getString("body","");if(token.isEmpty()){call.reject("GitHub token غير موجود");return;}if(!path.startsWith("/")||path.contains("\n")||path.contains("\r")){call.reject("مسار GitHub غير صالح");return;}new Thread(()->{HttpURLConnection c=null;try{URL u=new URL("https://api.github.com"+path);c=(HttpURLConnection)u.openConnection();c.setRequestMethod(method);c.setConnectTimeout(15000);c.setReadTimeout(20000);c.setRequestProperty("Authorization","Bearer "+token);c.setRequestProperty("Accept","application/vnd.github+json");c.setRequestProperty("X-GitHub-Api-Version","2022-11-28");if(!body.isEmpty()){c.setDoOutput(true);c.setRequestProperty("Content-Type","application/json");try(OutputStream out=c.getOutputStream()){out.write(body.getBytes(StandardCharsets.UTF_8));}}int code=c.getResponseCode();InputStream in=code>=400?c.getErrorStream():c.getInputStream();String data=in==null?"":new String(in.readAllBytes(),StandardCharsets.UTF_8);JSObject d=new JSObject();d.put("status",code);d.put("ok",code>=200&&code<300);d.put("data",data);getBridge().executeOnMainThread(()->call.resolve(d));}catch(Exception e){getBridge().executeOnMainThread(()->call.reject("فشل اتصال GitHub: "+e.getMessage()));}finally{if(c!=null)c.disconnect();}}).start();}
    @PluginMethod public void dispatchNativeBuild(PluginCall call){
        String repo=call.getString("repo","").trim();String token=call.getString("token","").trim();
        if(!repo.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")){call.reject("اكتب المستودع بصيغة owner/repository");return;}if(token.isEmpty()){call.reject("أدخل GitHub token من الإعدادات");return;}
        new Thread(()->{HttpURLConnection c=null;try{URL u=new URL("https://api.github.com/repos/"+repo+"/actions/workflows/build-apk.yml/dispatches");c=(HttpURLConnection)u.openConnection();c.setRequestMethod("POST");c.setConnectTimeout(15000);c.setReadTimeout(15000);c.setDoOutput(true);c.setRequestProperty("Authorization","Bearer "+token);c.setRequestProperty("Accept","application/vnd.github+json");c.setRequestProperty("X-GitHub-Api-Version","2022-11-28");c.setRequestProperty("Content-Type","application/json");try(OutputStream out=c.getOutputStream()){out.write("{\"ref\":\"main\"}".getBytes(StandardCharsets.UTF_8));}int code=c.getResponseCode();if(code!=200&&code!=204)throw new IOException("GitHub HTTP "+code);JSObject d=new JSObject();d.put("dispatched",true);d.put("workflow","build-apk.yml");d.put("repo",repo);getBridge().executeOnMainThread(()->call.resolve(d));}catch(Exception e){getBridge().executeOnMainThread(()->call.reject("تعذر بدء بناء APK Native: "+e.getMessage()));}finally{if(c!=null)c.disconnect();}}).start();
    }

    @PluginMethod public void openExternal(PluginCall call){try{String raw=call.getString("url","").trim();if(!raw.startsWith("https://"))throw new IOException("يسمح بفتح روابط HTTPS فقط");URI u=new URI(raw);String host=u.getHost();if(host==null)throw new IOException("رابط غير صالح");Intent i=new Intent(Intent.ACTION_VIEW,Uri.parse(u.toString()));i.addCategory(Intent.CATEGORY_BROWSABLE);getContext().startActivity(i);JSObject d=new JSObject();d.put("opened",true);d.put("url",u.toString());call.resolve(d);}catch(Exception e){call.reject("تعذر فتح الرابط: "+e.getMessage(),e);}}

    @PluginMethod public void searchWeb(PluginCall call){String q=call.getString("query","").trim();if(q.isEmpty()){call.reject("اكتب عبارة البحث");return;}new Thread(()->{try{
        String url="https://html.duckduckgo.com/html/?q="+URLEncoder.encode(q,"UTF-8");String html=request(url,12000);JSONArrayBuilder results=new JSONArrayBuilder();
        Matcher m=Pattern.compile("(?s)<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>.*?<a[^>]*class=\"result__snippet\"[^>]*>(.*?)</a>").matcher(html);
        int count=0;while(m.find()&&count<8){String link=decodeHtml(m.group(1));if(link.contains("uddg=")){try{link=URLDecoder.decode(link.substring(link.indexOf("uddg=")+5).split("&")[0],"UTF-8");}catch(Exception ignored){}}
            if(!link.startsWith("http"))continue;String title=stripHtml(m.group(2)),snippet=stripHtml(m.group(3));results.add(title,link,snippet);count++;}
        JSObject d=new JSObject();d.put("results",results.toJson());getBridge().executeOnMainThread(()->call.resolve(d));
    }catch(Exception e){getBridge().executeOnMainThread(()->call.reject("فشل البحث: "+e.getMessage()));}}).start();}

    @PluginMethod public void readUrl(PluginCall call){String u=call.getString("url","").trim();new Thread(()->{try{String html=request(validateUrl(u),18000);String title="";Matcher t=Pattern.compile("(?is)<title[^>]*>(.*?)</title>").matcher(html);if(t.find())title=stripHtml(t.group(1));String text=stripHtml(html).replaceAll("[ \\t]+"," ").replaceAll("\\n{3,}","\\n\\n");if(text.length()>30000)text=text.substring(0,30000);JSObject d=new JSObject();d.put("url",u);d.put("title",title);d.put("content",text);getBridge().executeOnMainThread(()->call.resolve(d));}catch(Exception e){getBridge().executeOnMainThread(()->call.reject("تعذر قراءة الصفحة: "+e.getMessage()));}}).start();}

    private String request(String url,int timeout)throws Exception{HttpURLConnection c=(HttpURLConnection)new URL(url).openConnection();c.setConnectTimeout(timeout);c.setReadTimeout(timeout);c.setInstanceFollowRedirects(true);c.setRequestProperty("User-Agent","Mozilla/5.0 (Android) VirtualAI/1.0");try{int code=c.getResponseCode();validateUrl(c.getURL().toString());InputStream in=code>=400?c.getErrorStream():c.getInputStream();if(in==null)throw new IOException("HTTP "+code);ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[8192];int n;while((n=in.read(b))>0){out.write(b,0,n);if(out.size()>4*1024*1024)break;}return out.toString("UTF-8");}finally{c.disconnect();}}
    private String validateUrl(String raw)throws Exception{URI u=new URI(raw);if(!"http".equalsIgnoreCase(u.getScheme())&& !"https".equalsIgnoreCase(u.getScheme()))throw new IOException("الرابط يجب أن يكون HTTP أو HTTPS");String host=u.getHost();if(host==null||host.equalsIgnoreCase("localhost")||host.endsWith(".local"))throw new IOException("الرابط المحلي ممنوع");for(java.net.InetAddress a:InetAddress.getAllByName(host)){if(a.isAnyLocalAddress()||a.isLoopbackAddress()||a.isLinkLocalAddress()||a.isSiteLocalAddress()||a.isMulticastAddress())throw new IOException("عنوان شبكة خاصة محظور");}return u.toString();}
    private String stripHtml(String s){return decodeHtml(s.replaceAll("(?is)<script[^>]*>.*?</script>|<style[^>]*>.*?</style>|<nav[^>]*>.*?</nav>|<footer[^>]*>.*?</footer>"," ").replaceAll("(?i)<br\\s*/?>|</p>|</div>|</h[1-6]>","\\n").replaceAll("(?s)<[^>]+>"," ").replaceAll("[\\r\\t]+"," "));}
    private String decodeHtml(String s){return s.replace("&amp;","&").replace("&quot;","\"").replace("&#39;","'").replace("&lt;","<").replace("&gt;",">").replace("&nbsp;"," ");}

    private File workspace(){File f=new File(getContext().getFilesDir(),"workspace");if(!f.exists())f.mkdirs();return f;}
    private File safeFile(String name)throws Exception{if(name==null||name.length()>220||name.startsWith("/")||name.contains("\\")||name.matches(".*(^|/)\\.\\.?(/|$).*"))throw new IOException("مسار ملف غير صالح");String[] parts=name.split("/");for(String part:parts)if(!part.matches("[A-Za-z0-9_. -]{1,100}")||part.equals(".")||part.equals(".."))throw new IOException("اسم مجلد أو ملف غير صالح");File root=workspace().getCanonicalFile();File f=new File(root,name).getCanonicalFile();if(!f.toPath().startsWith(root.toPath()))throw new IOException("مسار غير مسموح");File parent=f.getParentFile();if(parent!=null&&!parent.exists()&&!parent.mkdirs())throw new IOException("تعذر إنشاء المجلد");return f;}
    private void collectFiles(File root,File dir,org.json.JSONArray arr){File[] fs=dir.listFiles();if(fs==null)return;for(File f:fs){if(f.isHidden())continue;if(f.isDirectory()){collectFiles(root,f,arr);continue;}org.json.JSONObject o=new org.json.JSONObject();try{o.put("name",root.toPath().relativize(f.toPath()).toString().replace(File.separatorChar,'/'));o.put("size",f.length());arr.put(o);}catch(Exception ignored){}}}
    @PluginMethod public void listFiles(PluginCall call){JSObject d=new JSObject();org.json.JSONArray a=new org.json.JSONArray();File root=workspace();collectFiles(root,root,a);d.put("files",a);call.resolve(d);}
    private boolean blockedShellCommand(String command){return command.matches("(?is).*\\b(rm\\s+-rf|mkfs|dd\\s+if=|shutdown|reboot|su\\b|chmod\\s+777|/system/|package\\s+install).* ".trim());}
    private void rejectInvalidShell(PluginCall call,String command){if(command.isEmpty())throw new IllegalArgumentException("اكتب أمراً");if(command.length()>4000)throw new IllegalArgumentException("الأمر طويل جداً");if(blockedShellCommand(command))throw new IllegalArgumentException("هذا الأمر محظور داخل البيئة");}
    @PluginMethod public void executeShell(PluginCall call){String command=call.getString("command","").trim();try{rejectInvalidShell(call,command);}catch(Exception e){call.reject(e.getMessage());return;}new Thread(()->{try{Process p=new ProcessBuilder("/system/bin/sh","-c",command).directory(workspace()).redirectErrorStream(true).start();ByteArrayOutputStream out=new ByteArrayOutputStream();InputStream in=p.getInputStream();byte[] b=new byte[8192];long until=System.currentTimeMillis()+120000;int n;while((n=in.read(b))>0){out.write(b,0,n);if(out.size()>1024*1024)break;if(System.currentTimeMillis()>until){p.destroyForcibly();throw new IOException("انتهت مهلة الأمر 120 ثانية");}}int code=p.waitFor();JSObject d=new JSObject();d.put("exitCode",code);d.put("ok",code==0);d.put("output",out.toString("UTF-8"));getBridge().executeOnMainThread(()->call.resolve(d));}catch(Exception e){getBridge().executeOnMainThread(()->call.reject("فشل تشغيل الأمر: "+e.getMessage()));}}).start();}
    @PluginMethod public void startAgentCommand(PluginCall call){String command=call.getString("command","").trim();try{rejectInvalidShell(call,command);}catch(Exception e){call.reject(e.getMessage());return;}cleanupShellJobs();String taskId=UUID.randomUUID().toString();try{Process p=new ProcessBuilder("/system/bin/sh","-c",command).directory(workspace()).redirectErrorStream(true).start();ShellJob job=new ShellJob(taskId,p);shellJobs.put(taskId,job);Thread worker=new Thread(()->{try(InputStream in=p.getInputStream()){byte[] b=new byte[8192];int n;while((n=in.read(b))>0)job.append(new String(b,0,n,StandardCharsets.UTF_8));job.exitCode=p.waitFor();}catch(Exception e){job.append("\n[agent task error] "+e.getMessage());try{job.exitCode=p.waitFor();}catch(Exception ignored){job.exitCode=-1;}}finally{job.done=true;cleanupShellJobs();}},"agent-shell-"+taskId);worker.setDaemon(true);worker.start();JSObject d=new JSObject();d.put("taskId",taskId);d.put("started",true);call.resolve(d);}catch(Exception e){call.reject("فشل بدء المهمة: "+e.getMessage(),e);}}
    @PluginMethod public void waitAgentTask(PluginCall call){String taskId=call.getString("taskId","").trim();if(taskId.isEmpty()){call.reject("taskId مطلوب");return;}ShellJob job=shellJobs.get(taskId);if(job==null){call.reject("المهمة غير موجودة أو انتهت مدة الاحتفاظ بها");return;}int seconds=Math.max(0,Math.min(60,call.getInt("seconds",20)));long until=System.currentTimeMillis()+seconds*1000L;while(!job.done&&!Thread.currentThread().isInterrupted()&&System.currentTimeMillis()<until){try{Thread.sleep(100);}catch(InterruptedException e){Thread.currentThread().interrupt();break;}}cleanupShellJobs();JSObject d=new JSObject();d.put("taskId",taskId);d.put("done",job.done);d.put("exitCode",job.exitCode==null?org.json.JSONObject.NULL:job.exitCode);d.put("output",job.snapshot());call.resolve(d);}
    @PluginMethod public void stopAgentTask(PluginCall call){String taskId=call.getString("taskId","").trim();if(taskId.isEmpty()){call.reject("taskId مطلوب");return;}ShellJob job=shellJobs.get(taskId);if(job==null){call.reject("المهمة غير موجودة أو انتهت مدة الاحتفاظ بها");return;}if(!job.done){job.process.destroy();try{if(!job.process.waitFor(2,java.util.concurrent.TimeUnit.SECONDS))job.process.destroyForcibly();}catch(InterruptedException e){Thread.currentThread().interrupt();job.process.destroyForcibly();}}job.done=true;if(job.exitCode==null)job.exitCode=-1;cleanupShellJobs();JSObject d=new JSObject();d.put("stopped",true);d.put("taskId",taskId);call.resolve(d);}
    @PluginMethod public void readFile(PluginCall call){try{File f=safeFile(call.getString("name"));if(!f.exists())throw new IOException("الملف غير موجود");if(f.length()>2*1024*1024)throw new IOException("الملف أكبر من حد القراءة 2MB");String s=new String(java.nio.file.Files.readAllBytes(f.toPath()),StandardCharsets.UTF_8);JSObject d=new JSObject();d.put("name",f.getName());d.put("content",s);call.resolve(d);}catch(Exception e){call.reject(e.getMessage(),e);}}
    @PluginMethod public void writeFile(PluginCall call){try{File f=safeFile(call.getString("name"));String content=call.getString("content","");if(content.length()>1_000_000_000)throw new IOException("الملف أكبر من 1GB");if(f.exists()){File b=new File(f.getParentFile(),f.getName()+".backup");java.nio.file.Files.copy(f.toPath(),b.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);}try(FileOutputStream o=new FileOutputStream(f)){o.write(content.getBytes(StandardCharsets.UTF_8));}JSObject d=new JSObject();d.put("saved",true);d.put("name",f.getName());call.resolve(d);}catch(Exception e){call.reject("تعذر حفظ الملف: "+e.getMessage(),e);}}
    @PluginMethod public void exportFile(PluginCall call){String name=call.getString("name","created-file.txt");pendingExport=call;Intent i=new Intent(Intent.ACTION_CREATE_DOCUMENT);i.addCategory(Intent.CATEGORY_OPENABLE);i.setType("application/octet-stream");i.putExtra(Intent.EXTRA_TITLE,name);startActivityForResult(call,i,"fileExported");}
    private void addWorkspaceToZip(File root,File dir,ZipOutputStream zip)throws IOException{
        File[] files=dir.listFiles();if(files==null)return;
        Arrays.sort(files,Comparator.comparing(File::getName));
        for(File f:files){if(f.isHidden()||f.getName().endsWith(".backup"))continue;if(f.isDirectory()){addWorkspaceToZip(root,f,zip);continue;}
            String name=root.toPath().relativize(f.toPath()).toString().replace(File.separatorChar,'/');
            zip.putNextEntry(new ZipEntry(name));try(FileInputStream in=new FileInputStream(f)){byte[] b=new byte[8192];int n;while((n=in.read(b))>0)zip.write(b,0,n);}zip.closeEntry();
        }
    }
    private File createWorkspaceZip()throws IOException{
        File out=new File(getContext().getFilesDir(),"workspace-export.zip");
        try(FileOutputStream stream=new FileOutputStream(out);ZipOutputStream zip=new ZipOutputStream(stream)){addWorkspaceToZip(workspace(),workspace(),zip);}
        return out;
    }
    @PluginMethod public void saveZip(PluginCall call){new Thread(()->{try{File zip=createWorkspaceZip();JSObject d=new JSObject();d.put("saved",true);d.put("name",zip.getName());d.put("path",zip.getAbsolutePath());d.put("size",zip.length());getBridge().executeOnMainThread(()->call.resolve(d));}catch(Exception e){getBridge().executeOnMainThread(()->call.reject("تعذر إنشاء ZIP لمساحة العمل: "+e.getMessage(),e));}}).start();}
    @PluginMethod public void exportZip(PluginCall call){new Thread(()->{try{File zip=createWorkspaceZip();pendingZipExport=zip;Intent i=new Intent(Intent.ACTION_CREATE_DOCUMENT);i.addCategory(Intent.CATEGORY_OPENABLE);i.setType("application/zip");i.putExtra(Intent.EXTRA_TITLE,call.getString("name","workspace.zip"));getBridge().executeOnMainThread(()->startActivityForResult(call,i,"zipExported"));}catch(Exception e){getBridge().executeOnMainThread(()->call.reject("تعذر إنشاء ZIP لمساحة العمل: "+e.getMessage(),e));}}).start();}
    @ActivityCallback private void zipExported(PluginCall call,ActivityResult result){if(call==null)return;if(result.getResultCode()!=Activity.RESULT_OK||result.getData()==null||result.getData().getData()==null){call.reject("تم إلغاء تصدير ZIP");return;}try{if(pendingZipExport==null||!pendingZipExport.exists())throw new IOException("ملف ZIP غير موجود");Uri u=result.getData().getData();try(InputStream in=new FileInputStream(pendingZipExport);OutputStream out=getContext().getContentResolver().openOutputStream(u)){if(out==null)throw new IOException("تعذر فتح ملف التصدير");byte[] b=new byte[8192];int n;while((n=in.read(b))>0)out.write(b,0,n);}JSObject d=new JSObject();d.put("exported",true);d.put("name",pendingZipExport.getName());d.put("size",pendingZipExport.length());call.resolve(d);}catch(Exception e){call.reject("تعذر تصدير ZIP: "+e.getMessage(),e);}finally{pendingZipExport=null;}}
    @ActivityCallback private void fileExported(PluginCall call,ActivityResult result){if(call==null)return;if(result.getResultCode()!=Activity.RESULT_OK||result.getData()==null){call.reject("تم إلغاء التصدير");return;}try{String content=call.getString("content","");Uri u=result.getData().getData();try(OutputStream out=getContext().getContentResolver().openOutputStream(u)){if(out==null)throw new IOException("تعذر فتح الملف");out.write(content.getBytes(StandardCharsets.UTF_8));}JSObject d=new JSObject();d.put("exported",true);call.resolve(d);}catch(Exception e){call.reject(e.getMessage(),e);}}

    @PluginMethod public void chooseFile(PluginCall call){Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT);i.addCategory(Intent.CATEGORY_OPENABLE);i.setType("*/*");startActivityForResult(call,i,"fileChosen");}
    @ActivityCallback private void fileChosen(PluginCall call,ActivityResult result){if(call==null)return;if(result.getResultCode()!=Activity.RESULT_OK||result.getData()==null||result.getData().getData()==null){call.reject("لم يتم اختيار ملف");return;}Uri u=result.getData().getData();try{String name="ملف مرفق",mime=getContext().getContentResolver().getType(u);long size=-1;Cursor c=getContext().getContentResolver().query(u,null,null,null,null);if(c!=null){int n=c.getColumnIndex(OpenableColumns.DISPLAY_NAME),z=c.getColumnIndex(OpenableColumns.SIZE);if(c.moveToFirst()){if(n>=0)name=c.getString(n);if(z>=0&&!c.isNull(z))size=c.getLong(z);}c.close();}if(size>1_000L*1024*1024)throw new IOException("حجم الملف أكبر من 1GB");JSObject d=new JSObject();d.put("name",name);d.put("mime",mime==null?"application/octet-stream":mime);d.put("size",Math.max(0,size));d.put("large",size>12L*1024*1024);if(size<=12L*1024*1024){ByteArrayOutputStream out=new ByteArrayOutputStream();try(InputStream in=getContext().getContentResolver().openInputStream(u)){if(in==null)throw new IOException("تعذر قراءة الملف");byte[] b=new byte[65536];int n;while((n=in.read(b))>0)out.write(b,0,n);}byte[] bytes=out.toByteArray();d.put("base64",Base64.encodeToString(bytes,Base64.NO_WRAP));if((mime!=null&&mime.startsWith("text/"))||name.matches("(?i).*\\.(txt|md|json|csv|js|ts|html|css|xml|py|java|kt|log)$"))d.put("text",new String(bytes,StandardCharsets.UTF_8));}call.resolve(d);}catch(Exception e){call.reject("تعذر إرفاق الملف: "+e.getMessage(),e);}}

    @PluginMethod public void getSettings(PluginCall call){android.content.SharedPreferences p=getContext().getSharedPreferences(PREFS,0);JSObject d=new JSObject();d.put("provider",p.getString("provider","local"));d.put("model",p.getString("model","local-model"));d.put("apiBase",p.getString("apiBase","https://api.openai.com/v1"));d.put("githubRepo",p.getString("githubRepo",""));try{d.put("apiKey",decrypt(p.getString("apiKey","")));d.put("githubToken",decrypt(p.getString("githubToken","")));d.put("profiles",decrypt(p.getString("profiles","")));}catch(Exception e){d.put("apiKey","");d.put("profiles","");}call.resolve(d);}
    @PluginMethod public void saveSettings(PluginCall call){try{android.content.SharedPreferences p=getContext().getSharedPreferences(PREFS,0);String key=call.getString("apiKey","");String profiles=call.getString("profiles","");p.edit().putString("provider",call.getString("provider","local")).putString("model",call.getString("model","local-model")).putString("apiBase",call.getString("apiBase","https://api.openai.com/v1")).putString("apiKey",encrypt(key)).putString("profiles",encrypt(profiles)).putString("githubRepo",call.getString("githubRepo","")).putString("githubToken",encrypt(call.getString("githubToken",""))).apply();JSObject d=new JSObject();d.put("saved",true);call.resolve(d);}catch(Exception e){call.reject("تعذر حفظ الإعدادات: "+e.getMessage(),e);}}
    private SecretKey getSecretKey()throws Exception{KeyStore ks=KeyStore.getInstance("AndroidKeyStore");ks.load(null);if(ks.containsAlias(KEY_ALIAS))return (SecretKey)ks.getKey(KEY_ALIAS,null);KeyGenerator kg=KeyGenerator.getInstance("AES","AndroidKeyStore");android.security.keystore.KeyGenParameterSpec spec=new android.security.keystore.KeyGenParameterSpec.Builder(KEY_ALIAS,android.security.keystore.KeyProperties.PURPOSE_ENCRYPT|android.security.keystore.KeyProperties.PURPOSE_DECRYPT).setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE).build();kg.init(spec);return kg.generateKey();}
    private String encrypt(String s)throws Exception{if(s==null||s.isEmpty())return "";Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,getSecretKey());byte[] iv=c.getIV(),data=c.doFinal(s.getBytes(StandardCharsets.UTF_8));byte[] all=new byte[iv.length+data.length];System.arraycopy(iv,0,all,0,iv.length);System.arraycopy(data,0,all,iv.length,data.length);return Base64.encodeToString(all,Base64.NO_WRAP);}
    private String decrypt(String s)throws Exception{if(s==null||s.isEmpty())return "";byte[] all=Base64.decode(s,Base64.NO_WRAP),iv=Arrays.copyOfRange(all,0,12),data=Arrays.copyOfRange(all,12,all.length);Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.DECRYPT_MODE,getSecretKey(),new GCMParameterSpec(128,iv));return new String(c.doFinal(data),StandardCharsets.UTF_8);}
    private static class JSONArrayBuilder{org.json.JSONArray a=new org.json.JSONArray();void add(String t,String u,String s){org.json.JSONObject o=new org.json.JSONObject();try{o.put("title",t);o.put("url",u);o.put("snippet",s);a.put(o);}catch(Exception ignored){}}org.json.JSONArray toJson(){return a;}}
}
