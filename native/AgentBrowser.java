package com.virtualai.local;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.webkit.CookieManager;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.util.Locale;
import java.util.regex.Pattern;

/** Detached, agent-owned WebView. It is never an external browser or Custom Tab. */
public final class AgentBrowser {
    public interface Callback { void success(String json); void failure(String message); }
    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static AgentBrowser instance;
    private final Context context;
    private final WebView webView;
    private volatile String lastUrl = "";
    private volatile long lastLoadAt = 0L;
    private volatile boolean loading;
    private volatile Callback pageCallback;
    private Runnable idleRunnable;

    private AgentBrowser(Context c) {
        context = c.getApplicationContext();
        webView = new WebView(context);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setSupportZoom(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                try { validateUrl(request.getUrl().toString()); return false; }
                catch (Exception e) { failPending(e.getMessage()); return true; }
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, String url) {
                try { validateUrl(url); return false; }
                catch (Exception e) { failPending(e.getMessage()); return true; }
            }
            @Override public void onPageStarted(WebView view, String url, Bitmap favicon) { loading = true; lastUrl = url; }
            @Override public void onPageFinished(WebView view, String url) {
                loading = false; lastUrl = url; lastLoadAt = System.currentTimeMillis();
                scheduleIdle();
            }
            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request == null || request.isForMainFrame()) failPending("خطأ تحميل الصفحة: " + (error == null ? "غير معروف" : error.getDescription()));
            }
            @Override public void onReceivedSslError(WebView view, SslErrorHandler handler, android.net.http.SslError error) {
                handler.cancel(); failPending("تم رفض شهادة SSL غير الموثوقة؛ لم يتم تجاوز تحذير الأمان");
            }
        });
        CookieManager.getInstance().setAcceptCookie(true);
        webView.setBackgroundColor(android.graphics.Color.WHITE);
        webView.measure(android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY), android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY));
        webView.layout(0, 0, 1080, 1920);
    }

    public static AgentBrowser get(Context c) {
        synchronized (LOCK) { if (instance == null) instance = new AgentBrowser(c); return instance; }
    }
    public WebView getWebView() { return webView; }
    public String getLastUrl() { return lastUrl; }
    public long getLastLoadAt() { return lastLoadAt; }

    public void navigate(String raw, Callback cb) {
        MAIN.post(() -> { try { String url = validateUrl(raw); pageCallback = cb; loading = true; webView.loadUrl(url); } catch (Exception e) { cb.failure(e.getMessage()); } });
    }
    public void read(Callback cb) {
        evaluate("(function(){var a=function(s){return Array.prototype.slice.call(document.querySelectorAll(s)).map(function(e){return {text:(e.innerText||e.value||e.getAttribute('aria-label')||'').trim(),href:e.href||'',type:e.type||'',name:e.name||'',id:e.id||'',selector:e.id?'#'+e.id:(e.name?e.tagName.toLowerCase()+'[name=\\\"'+e.name+'\\\"]':e.tagName.toLowerCase())};});};return JSON.stringify({title:document.title||'',url:location.href,text:(document.body?document.body.innerText:'').slice(0,50000),links:a('a'),buttons:a('button,input[type=button],input[type=submit]'),inputs:a('input,textarea,select')});})()", cb);
    }
    public void click(String selector, String text, Callback cb) {
        String js = "(function(){var e=null,s=" + q(selector) + ",t=" + q(text) + ";if(s)e=document.querySelector(s);if(!e&&t){var x=[].slice.call(document.querySelectorAll('a,button,input,[role=button]'));e=x.find(function(n){return ((n.innerText||n.value||n.getAttribute('aria-label')||'').trim()===t);})}if(!e)return JSON.stringify({ok:false,error:'العنصر غير موجود'});e.click();return JSON.stringify({ok:true});})()";
        evaluate(js, cb);
    }
    public void fill(String selector, String value, Callback cb) {
        String js = "(function(){var e=document.querySelector(" + q(selector) + ");if(!e)return JSON.stringify({ok:false,error:'حقل الإدخال غير موجود'});e.focus();e.value=" + q(value) + ";e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));return JSON.stringify({ok:true});})()";
        evaluate(js, cb);
    }
    public void back(Callback cb) { MAIN.post(() -> { if (!webView.canGoBack()) { cb.failure("لا توجد صفحة سابقة"); return; } pageCallback = cb; webView.goBack(); }); }
    public void waitForIdle(Callback cb) { MAIN.post(() -> { if (!loading) { cb.success(stateJson()); } else { pageCallback = cb; scheduleIdle(); } }); }
    public void screenshot(Callback cb) { MAIN.post(() -> { try { Bitmap b=Bitmap.createBitmap(Math.max(1,webView.getWidth()),Math.max(1,webView.getHeight()),Bitmap.Config.ARGB_8888); webView.draw(new Canvas(b)); ByteArrayOutputStream o=new ByteArrayOutputStream(); b.compress(Bitmap.CompressFormat.PNG,100,o); b.recycle(); cb.success("{\"mime\":\"image/png\",\"base64\":\""+Base64.encodeToString(o.toByteArray(),Base64.NO_WRAP)+"\"}"); } catch(Exception e) { cb.failure("تعذر التقاط المتصفح الداخلي: "+e.getMessage()); } }); }
    public void requestUser(Activity activity, String raw, Callback cb) { try { String url=validateUrl(raw); Intent i=new Intent(activity,AgentBrowserActivity.class); i.putExtra(AgentBrowserActivity.EXTRA_URL,url); i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP); activity.startActivity(i); cb.success("{\"opened\":true,\"url\":"+q(url)+"}"); } catch(Exception e) { cb.failure(e.getMessage()); } }

    public void runScript(String script, Callback cb) {
        if (script == null || script.trim().isEmpty()) { cb.failure("نص JavaScript فارغ"); return; }
        if (script.length() > 100000) { cb.failure("نص JavaScript أطول من الحد المسموح"); return; }
        evaluate("(function(){try{return JSON.stringify({ok:true,result:(function(){" + script + "})()});}catch(e){return JSON.stringify({ok:false,error:String(e&&e.message||e)});}})()", cb);
    }

    private void evaluate(String js, Callback cb) { MAIN.post(() -> webView.evaluateJavascript(js, value -> { if (value == null || "null".equals(value)) cb.failure("لم تُرجع WebView نتيجة فعلية"); else cb.success(unquote(value)); })); }
    private void scheduleIdle() { if (idleRunnable != null) MAIN.removeCallbacks(idleRunnable); idleRunnable=() -> { Callback c=pageCallback; pageCallback=null; if(c!=null)c.success(stateJson()); }; MAIN.postDelayed(idleRunnable,250); }
    private String stateJson(){return "{\"ok\":true,\"url\":"+q(lastUrl)+",\"loadedAt\":"+lastLoadAt+"}";}
    private void failPending(String msg){ loading=false; Callback c=pageCallback; pageCallback=null; if(c!=null)c.failure(msg==null?"فشل المتصفح الداخلي":msg); }
    private static String unquote(String v){ if(v.length()>=2&&v.charAt(0)=='"'){try{return new org.json.JSONTokener(v).nextValue().toString();}catch(Exception ignored){}} return v; }
    private static String q(String s){ if(s==null)s=""; try{return org.json.JSONObject.quote(s);}catch(Exception e){return "\"\"";} }
    public static String validateUrl(String raw) throws Exception { if(raw==null||raw.trim().isEmpty())throw new IOException("الرابط فارغ"); URI u=new URI(raw.trim()); String scheme=u.getScheme(); if(!"http".equalsIgnoreCase(scheme)&&!"https".equalsIgnoreCase(scheme))throw new IOException("يسمح بروابط HTTP وHTTPS فقط"); String h=u.getHost(); if(h==null||h.equalsIgnoreCase("localhost")||h.endsWith(".local"))throw new IOException("روابط localhost والشبكات المحلية محظورة"); for(InetAddress a:InetAddress.getAllByName(h)){if(a.isAnyLocalAddress()||a.isLoopbackAddress()||a.isLinkLocalAddress()||a.isSiteLocalAddress()||a.isMulticastAddress())throw new IOException("عنوان شبكة خاصة أو محلية محظور");} return u.toString(); }
}
