package com.virtualai.local;

import android.app.Activity;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.webkit.WebView;

/** User-takeover surface for the agent-owned WebView; not exported and not a manual browser. */
public class AgentBrowserActivity extends Activity {
    public static final String EXTRA_URL = "agent_browser_url";
    private FrameLayout container;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        container = new FrameLayout(this);
        WebView view = AgentBrowser.get(this).getWebView();
        if (view.getParent() instanceof ViewGroup) ((ViewGroup)view.getParent()).removeView(view);
        container.addView(view, new FrameLayout.LayoutParams(-1, -1));
        setContentView(container);
        String url = getIntent().getStringExtra(EXTRA_URL);
        if (url != null && !url.trim().isEmpty()) AgentBrowser.get(this).navigate(url, new AgentBrowser.Callback() {
            @Override public void success(String json) { }
            @Override public void failure(String message) { }
        });
    }

    @Override protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent); setIntent(intent);
        String url = intent.getStringExtra(EXTRA_URL);
        if (url != null && !url.trim().isEmpty()) AgentBrowser.get(this).navigate(url, new AgentBrowser.Callback() {
            @Override public void success(String json) { }
            @Override public void failure(String message) { }
        });
    }

    @Override protected void onDestroy() {
        if (container != null) {
            WebView view = AgentBrowser.get(this).getWebView();
            if (view.getParent() == container) container.removeView(view);
        }
        super.onDestroy();
    }
}
