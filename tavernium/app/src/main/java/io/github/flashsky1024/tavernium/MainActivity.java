/*
 * Copyright (C) 2026 flashsky1024
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package io.github.flashsky1024.tavernium;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Message;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.ConsoleMessage;
import android.webkit.DownloadListener;
import android.webkit.HttpAuthHandler;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebViewDatabase;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.text.TextUtils;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private static final String TAG = "TavernKeep";

    /**
     * 心跳注入脚本。首次注入时安装“页面始终可见”补丁；之后每 30 秒由原生 Handler
     * 重新注入时只调用 __tkHbPing()，让页面里的在途网络请求有机会续上 CPU 唤醒锁。
     * 旧版本在这里直接 return，心跳对已经注入过的页面等于空转——长流式回复因此
     * 会在 NET_WAKELOCK 到期后被系统挂起（见 NET_LIFECYCLE_JS）。
     */
    private static final String HEARTBEAT_JS = "(function(){try{"
            + "if(window.__tkHb){try{if(window.__tkHbPing)window.__tkHbPing();}catch(e0){}return;}"
            + "window.__tkHb=1;"
            + "Object.defineProperty(document,'visibilityState',{get:function(){return 'visible';},configurable:true});"
            + "Object.defineProperty(document,'hidden',{get:function(){return false;},configurable:true});"
            + "Object.defineProperty(document,'hasFocus',{value:function(){return true;},configurable:true});"
            + "window.hasFocus=function(){return true;};"
            + "var block=function(e){e.stopImmediatePropagation();};"
            + "window.addEventListener('visibilitychange',block,true);"
            + "document.addEventListener('visibilitychange',block,true);"
            + "window.addEventListener('webkitvisibilitychange',block,true);"
            + "document.addEventListener('webkitvisibilitychange',block,true);"
            + "window.addEventListener('blur',block,true);"
            + "window.addEventListener('pagehide',block,true);"
            + "if(document.webkitHidden!==undefined){"
            + "Object.defineProperty(document,'webkitHidden',{get:function(){return false;},configurable:true});"
            + "Object.defineProperty(document,'webkitVisibilityState',{get:function(){return 'visible';},configurable:true});}"
            + "try{if(window.screen&&window.screen.orientation&&!window.__tkOrientHooked){"
            + "window.__tkOrientHooked=true;"
            + "screen.orientation.lock=function(){return Promise.resolve();};"
            + "screen.orientation.unlock=function(){};}}catch(e2){}"
            + "console.log('[TavernKeep] heartbeat js injected');"
            + "}catch(e){console.log('[TavernKeep] inject error',e);}})();";

    /**
     * 网络请求生命周期跟踪：在途 fetch / XHR 期间让原生按需唤醒锁持续续期。
     *
     * <p>旧实现只在 fetch/XHR 打开时调一次 noteNetActivity，而原生锁只有 60 秒且不会
     * 自动续；流式回复（SSE）是一次长时间不结束的 fetch，60 秒后再无 JS 调用，
     * 锁屏/后台时 CPU 被挂起，连接随之断掉。这里改成：</p>
     * <ul>
     *   <li>fetch 从发起到响应体消费结束、XHR 从 send 到 loadend 全程记为 active；</li>
     *   <li>响应体经 pipeThrough / pipeTo / getReader / 异步迭代消费时，每收到一块数据
     *       就续期（节流到 15 秒一次 IPC）；text / json 等整包读取在完成前保持 active；</li>
     *   <li>原生每 30 秒的心跳注入会调用 __tkHbPing()，在 active 期间主动续锁，
     *       因此即使页面 JS 定时器被后台节流，也不会在 60 秒后掉锁；</li>
     *   <li>没有任何 active 请求时立即调用 netIdle 释放锁，未消费的响应 5 分钟后兜底结束，
     *       单个请求最长保持 30 分钟，避免悬挂请求永久耗电。</li>
     * </ul>
     */
    private static final String NET_LIFECYCLE_JS = "(function(){try{"
            + "if(window.__tkNetHooked)return;window.__tkNetHooked=1;"
            + "var reqs=[],seq=0,lastCall=0,TICK=15000,MAX_HOLD=1800000,UNCONSUMED=300000;"
            + "var now=function(){return Date.now();};"
            + "var call=function(){var t=now();if(t-lastCall<TICK)return;lastCall=t;"
            + "try{if(window.TavernKeep&&window.TavernKeep.noteNetActivity)bridge.noteNetActivity();}catch(e){}};"
            + "var begin=function(){var r={id:++seq,start:now(),last:now(),state:'pending',tracked:false,ended:false};"
            + "reqs.push(r);lastCall=0;call();return r;};"
            + "var note=function(r){if(!r||r.ended)return;r.last=now();call();};"
            + "var end=function(r){if(!r||r.ended)return;r.ended=true;"
            + "var i=reqs.indexOf(r);if(i>=0)reqs.splice(i,1);"
            + "if(!reqs.length){lastCall=0;try{if(window.TavernKeep&&window.TavernKeep.netIdle)bridge.netIdle();}catch(e){}}};"
            + "var sweep=function(){var t=now();for(var i=reqs.length-1;i>=0;i--){var r=reqs[i];"
            + "if(t-r.start>MAX_HOLD||(r.state==='body'&&!r.tracked&&t-r.last>UNCONSUMED))end(r);}"
            + "if(reqs.length)call();};"
            + "window.__tkHbPing=function(){try{sweep();}catch(e){}};"
            + "var owners=(typeof WeakMap==='function')?new WeakMap():null;"
            + "var own=function(stream,r){if(owners)try{owners.set(stream,r);}catch(e){}};"
            + "var owner=function(stream){if(!owners)return null;try{return owners.get(stream)||null;}catch(e){return null;}};"
            + "var RS=window.ReadableStream,TS=window.TransformStream,origPipeThrough=null,tap=null;"
            + "if(RS&&RS.prototype&&typeof RS.prototype.pipeThrough==='function'&&typeof TS==='function'){"
            + "origPipeThrough=RS.prototype.pipeThrough;"
            + "tap=function(stream,r){return origPipeThrough.call(stream,new TS({"
            + "transform:function(chunk,ctrl){note(r);ctrl.enqueue(chunk);},"
            + "flush:function(){end(r);},cancel:function(){end(r);}}));};"
            + "RS.prototype.pipeThrough=function(){"
            + "var r=owner(this);if(!r||r.ended)return origPipeThrough.apply(this,arguments);"
            + "r.tracked=true;note(r);var tapped=tap(this,r);"
            + "return origPipeThrough.apply(tapped,arguments);};"
            + "var origPipeTo=RS.prototype.pipeTo;"
            + "if(typeof origPipeTo==='function'){RS.prototype.pipeTo=function(){"
            + "var r=owner(this);if(!r||r.ended)return origPipeTo.apply(this,arguments);"
            + "r.tracked=true;note(r);return origPipeTo.apply(tap(this,r),arguments);};}"
            + "var origGetReader=RS.prototype.getReader;"
            + "if(typeof origGetReader==='function'){RS.prototype.getReader=function(){"
            + "var r=owner(this);if(!r||r.ended)return origGetReader.apply(this,arguments);"
            + "r.tracked=true;note(r);var inner=origGetReader.apply(this,arguments);"
            + "var w={};"
            + "w.read=function(){var p=inner.read();p.then(function(x){if(x&&x.done)end(r);else note(r);},function(){end(r);});return p;};"
            + "w.cancel=function(reason){end(r);return inner.cancel(reason);};"
            + "w.releaseLock=function(){return inner.releaseLock();};"
            + "try{Object.defineProperty(w,'closed',{get:function(){return inner.closed;}});}catch(e){}"
            + "return w;};}"
            + "if(typeof Symbol!=='undefined'&&Symbol.asyncIterator&&typeof RS.prototype[Symbol.asyncIterator]==='function'){"
            + "var origIter=RS.prototype[Symbol.asyncIterator];"
            + "RS.prototype[Symbol.asyncIterator]=function(){"
            + "var r=owner(this);if(!r||r.ended)return origIter.apply(this,arguments);"
            + "r.tracked=true;note(r);var rd=this.getReader();var it={};"
            + "it.next=function(){return rd.read();};"
            + "it.return=function(v){end(r);return rd.cancel(v).then(function(){return {done:true,value:v};});};"
            + "it.throw=function(e){end(r);return rd.cancel(e).then(function(){throw e;});};"
            + "it[Symbol.asyncIterator]=function(){return it;};return it;};}"
            + "}"
            + "var wrapResp=function(resp,r){"
            + "if(!resp||!resp.body){end(r);return;}"
            + "own(resp.body,r);r.state='body';"
            + "var names=['json','text','arrayBuffer','blob','formData','bytes'];"
            + "for(var i=0;i<names.length;i++){(function(n){var orig=resp[n];if(typeof orig!=='function')return;"
            + "resp[n]=function(){r.tracked=true;note(r);var out;try{out=orig.apply(resp,arguments);}catch(e){end(r);throw e;}"
            + "out.then(function(v){end(r);},function(){end(r);});return out;};})(names[i]);}"
            + "};"
            + "if(window.fetch&&typeof window.fetch==='function'){var origFetch=window.fetch;"
            + "window.fetch=function(){var r=begin();var p;try{p=origFetch.apply(this||window,arguments);}catch(e){end(r);throw e;}"
            + "return p.then(function(resp){try{wrapResp(resp,r);}catch(e){end(r);}return resp;},function(e){end(r);throw e;});};}"
            + "if(window.XMLHttpRequest&&window.XMLHttpRequest.prototype&&typeof window.XMLHttpRequest.prototype.send==='function'){"
            + "var xp=window.XMLHttpRequest.prototype,origSend=xp.send;"
            + "xp.send=function(){var r=begin();var self=this;try{self.addEventListener('progress',function(){note(r);});"
            + "self.addEventListener('loadend',function(){end(r);});}catch(e){}"
            + "try{return origSend.apply(self,arguments);}catch(e){end(r);throw e;}};}"
            + "}catch(e){console.log('[TavernKeep] net hook error',e);}})();";

    private static final String BLOB_DOWNLOAD_JS = "(function(){try{if(window.__tkBlobHooked)return;window.__tkBlobHooked=1;var blobMap={};var origCreate=window.URL.createObjectURL;window.URL.createObjectURL=function(obj){var u=origCreate.call(this,obj);try{if(obj instanceof Blob)blobMap[u]=obj;}catch(e){}return u;};var origRevoke=window.URL.revokeObjectURL;window.URL.revokeObjectURL=function(u){try{delete blobMap[u];}catch(e){}return origRevoke.call(this,u);};function extOf(m){m=String(m||'').toLowerCase();if(m.indexOf('json')>=0)return '.json';if(m.indexOf('zip')>=0)return '.zip';if(m.indexOf('csv')>=0)return '.csv';if(m.indexOf('markdown')>=0)return '.md';if(m.indexOf('html')>=0)return '.html';if(m.indexOf('plain')>=0)return '.txt';if(m.indexOf('png')>=0)return '.png';if(m.indexOf('jpeg')>=0)return '.jpg';if(m.indexOf('svg')>=0)return '.svg';if(m.indexOf('pdf')>=0)return '.pdf';return '';}function nameOf(a,b){var n='';try{n=String(a.getAttribute('download')||'');}catch(e){}if(!n&&a&&a.download)n=String(a.download);n=n.trim();if(!n)n='tavernium-'+Date.now();if(n.indexOf('.')<0)n+=extOf(b&&b.type);return n;}function send(a,b){if(!b)return false;var n=nameOf(a,b);var m=b.type||'application/octet-stream';try{window.__tkLastBlob={name:n,mime:m,size:b.size,ts:Date.now()};}catch(e){}var fr=new FileReader();fr.onload=function(){try{var s=String(fr.result||'');var i=s.indexOf(',');if(i<0)return;if(window.TavernKeep&&window.TavernKeep.saveBlob)bridge.saveBlob(n,m,s.slice(i+1));}catch(e){}};fr.onerror=function(){console.error('[tk] blob read failed');};fr.readAsDataURL(b);return true;}function handle(a,ev){if(!a)return false;var h='';try{h=String(a.href||'');}catch(e){}if(h.slice(0,5)!=='blob:'&&h.slice(0,5)!=='data:')return false;var has=false;try{has=a.hasAttribute('download');}catch(e){}if(!has&&!a.download)return false;if(ev){ev.preventDefault();ev.stopPropagation();}var b=null;try{b=blobMap[h];}catch(e){}if(b){send(a,b);return true;}try{fetch(h).then(function(r){return r.blob();}).then(function(x){send(a,x);}).catch(function(){});}catch(e){}return true;}var proto=window.HTMLAnchorElement&&HTMLAnchorElement.prototype;if(proto&&proto.click){var oc=proto.click;proto.click=function(){try{if(handle(this,null))return;}catch(e){}return oc.apply(this,arguments);};}document.addEventListener('click',function(e){var path=null;try{path=e.composedPath?e.composedPath():null;}catch(x){}var a=null;if(path){for(var i=0;i<path.length;i++){var n=path[i];if(n&&n.tagName&&String(n.tagName).toUpperCase()==='A'){a=n;break;}}}if(!a){var t=e.target;a=t&&t.closest?t.closest('a'):null;}if(a)handle(a,e);},true);console.log('[TavernKeep] blob download hook v2');}catch(e){console.log('[TavernKeep] blob hook error',e);}})();";

    /** 把心跳、网络生命周期、下载与错误脚本合并成一次 evaluateJavascript，减少跨进程 IPC。 */
    /**
     * JS 错误捕获：页面里未处理的异常、Promise rejection 以及**资源加载失败**转发到
     * console.error，由 onConsoleMessage 收进日志——SillyTavern 前端报错时不用连电脑看控制台。
     * capture=true 会同时收到 &lt;script&gt;/&lt;link&gt;/&lt;img&gt; 的加载失败事件，这类事件没有
     * message，必须从 e.target 取 src/href 才能知道是哪个资源挂了。
     * 每秒最多 5 条，避免错误风暴刷爆日志。
     */
    private static final String JS_ERROR_HOOK = "(function(){try{if(window.__tkErrHooked)return;window.__tkErrHooked=1;var n=0,t=0;function r(m){var now=Date.now();if(now-t>1000){n=0;t=now;}if(++n>5)return;console.error('[tk-js] '+m);}function dg(el){try{var s=el.tagName||'?';if(el.id)s+='#'+el.id;var c=el.className;if(typeof c==='string'&&c.trim())s+='.'+c.trim().split(' ').slice(0,3).join('.');var p=el.parentElement;if(!p)return s+'{detached}';var ps=p.tagName;if(p.id)ps+='#'+p.id;var pc=p.className;if(typeof pc==='string'&&pc.trim())ps+='.'+pc.trim().split(' ').slice(0,2).join('.');return s+' in '+ps}catch(e){return '?'}}window.addEventListener('error',function(e){var x=e.target;if(x&&(x.src||x.href)){try{if(x.tagName==='IMG'){if(x.naturalWidth===1){return;}if(x.hasAttribute&&x.hasAttribute('src')){var _s=x.getAttribute('src');if(_s!==null&&String(_s).trim()===''){return;}}}}catch(_e0){}var u=String(x.src||x.href);if(u.length>110)u=u.slice(0,107)+'...';var h=String(x.outerHTML||'');if(h.length>130)h=h.slice(0,130)+'...';r('resource failed: '+(x.tagName||'?')+' '+u+' | el='+dg(x)+' | connected='+(x.isConnected===false?'no':'yes')+' | html='+h);return;}r((e.message||'error')+' @ '+(e.filename||'?')+':'+(e.lineno||0));},true);window.addEventListener('unhandledrejection',function(e){var y=e.reason;r('unhandled rejection: '+(y&&y.message?y.message:String(y)));});}catch(e){}})();";

    private static final String INJECT_JS = HEARTBEAT_JS + NET_LIFECYCLE_JS + BLOB_DOWNLOAD_JS + JS_ERROR_HOOK;

    private static final long HEARTBEAT_INTERVAL_MS = 30000L;
    /** 唤醒锁时长 5 分钟：正常情况下流式请求会持续续期，clear 只在异常/停顿时尽快放锁。 */
    private static final long NET_WAKELOCK_MS = 300000L;
    /** 唤醒锁剩余时间还超过该值时不重复 acquire/release，减少抖动。 */
    private static final long NET_WAKELOCK_RENEW_MS = 60000L;

    private static final String EMPTY = "";
    private static final String DEFAULT_SERVER_URL = "";
    private static final String SERVER_URL_HELP =
            "公网地址需要 https://；http:// 仅限私有网络（含 Tailscale 等组网）或手动信任的地址。";
    private static final int FILE_CHOOSER_REQUEST = 1001;
    private static final String EXTRA_ALLOW_MULTIPLE = "android.intent.extra.ALLOW_MULTIPLE";
    private static final int REPLY_PERMISSION_REQUEST = 1002;
    private static final String PREFS_NAME = "tavernkeep_prefs";
    private static final String PREF_KEEP_SCREEN_ON = "keep_screen_on";
    private static final String PREF_PASS = "basic_auth_pass";
    private static final String PREF_PAUSE_IN_BACKGROUND = "pause_in_background";
    private static final String PREF_SERVER_URL = "server_url";
    private static final String PREF_USER = "basic_auth_user";
    private static final String PREF_PERF_MONITOR = "perf_monitor";
    private static final String PREF_VERBOSE_LOG = "verbose_log";
    private static final String PREF_FRAME_RATE = "frame_rate_limit";
    private static final String PREF_REPLY_NOTIFICATIONS = "reply_notifications";
    /** jsDelivr 加速：开启后用第三方镜像替换 cdn.jsdelivr.net（仅静态资源）。 */
    private static final String PREF_JSD_ACCEL = "jsd_accel";
    /** 挖孔屏适配：0 自适应（内容延伸到短边）/ 1 强制铺满 / 2 避开挖孔。 */
    private static final String PREF_CUTOUT_MODE = "cutout_mode";
    private static final int CUTOUT_ADAPTIVE = 0;
    private static final int CUTOUT_ALWAYS = 1;
    private static final int CUTOUT_NEVER = 2;
    /** 顶部状态栏常显（时间、电量、信号）；默认关闭，保持原来的沉浸全屏。 */
    private static final String PREF_SHOW_STATUS_BAR = "show_status_bar";
    /** 用户手动信任的明文 http origin（精确到 scheme://host:port）。 */
    private static final String PREF_TRUSTED_HTTP = "trusted_http_origins";
    /** 用户额外添加的第三方登录域名（Discord / SSO 门户），叠加在内置列表之上。 */
    private static final String PREF_LOGIN_HOSTS = "login_hosts";
    /** 站外链接是否交给系统浏览器；关闭后所有 http(s) 链接都在应用内打开。 */
    private static final String PREF_OPEN_EXTERNAL = "open_external";
    /**
     * 内置的第三方登录域名。
     *
     * <p>OAuth 必须在同一个 WebView 里走完：把授权页丢到系统浏览器，cookie 会落在
     * 浏览器自己的存储里，回调回来 WebView 依旧未登录。这几个是 SillyTavern 及其
     * 常见前置代理会跳转的域名，其余（自建 Authentik、Keycloak 等）由用户自己加。</p>
     */
    private static final String[] DEFAULT_LOGIN_HOSTS = new String[]{
            "discord.com", "discordapp.com",
            "accounts.google.com", "github.com",
            "login.microsoftonline.com", "appleid.apple.com",
            "cloudflareaccess.com"
    };
    private static final String JSD_MIRROR_BASE = "https://jsd.onmicrosoft.cn";
    private static final String JSD_PROBE_PATH = "/npm/jquery@3.7.1/package.json";

    /** 新版三态：0 关闭 / 1 普通挂机 / 2 防烧屏挂机。 */
    private static final String PREF_IDLE_MODE = "idle_mode_v2";
    /** 是否已提示过"普通挂机不防烧屏"（只提示一次，避免每次切换都弹）。 */
    private static final String PREF_NORMAL_IDLE_WARNED = "idle_normal_warned";
    /** 电池优化白名单只在首次自动引导一次，之后从「调试与诊断」手动进入。 */
    private static final String PREF_BATTERY_PROMPTED = "battery_opt_prompted";
    /** 上次启动时见过的 versionCode；升级后首次启动用它判断是否展示更新说明。 */
    private static final String PREF_LAST_SEEN_VERSION = "last_seen_version_code";
    /** blob 下载的 base64 上限：64MB 文本约 48MB 文件，再大基本是异常调用，宁可拒绝也别 OOM。 */
    private static final int MAX_BLOB_BASE64_CHARS = 64 * 1024 * 1024;
    private static final int IDLE_OFF = 0;
    private static final int IDLE_NORMAL = 1;
    private static final int IDLE_BURNIN = 2;

    /**
     * 挂机模式锁定的帧率上限。取 1fps：页面几乎是静止的（一秒钟只重绘一次），
     * 聊天生成仍由 JS 定时器与网络驱动，不依赖帧率。若用户原本设得更低则沿用更低值。
     */
    private static final int IDLE_FPS = 1;

    /** 帧率上限候选值：0 表示系统默认（不节流），其余从省电到流畅排列。 */
    private static final int[] FRAME_RATE_OPTIONS = {0, 20, 30, 45, 60, 90, 120};
    private static final String[] FRAME_RATE_LABELS = {
            "系统默认（不限制）", "20 fps（挂机最省电）", "30 fps（省电）", "45 fps（平衡）",
            "60 fps（流畅）", "90 fps（高刷屏）", "120 fps（高刷屏）"};
    /** 自定义帧率的合法区间。 */
    private static final int FRAME_RATE_MIN = 5;
    private static final int FRAME_RATE_MAX = 240;

    /**
     * 帧率上限的 JS 侧实现：包装 requestAnimationFrame，按 window.__tkMinFrameInterval
     * （毫秒）限制最小帧间隔。值为 0 时原样透传，几乎零开销。
     * 之所以在页面里做节流而不是只调系统刷新率：系统级 API 只是"首选刷新率"提示，
     * 真正吃掉 CPU 的是每帧的 JS 回调 + 布局 + 绘制，必须在源头减少帧数。
     * 用单引号书写，避免 Java 字符串转义（该常量会被验证脚本原样提取给 node 测试）。
     */
    private static final String FRAME_RATE_HOOK_JS = "(function(){try{if(window.__tkRafHooked)return;window.__tkRafHooked=1;var O=window.requestAnimationFrame;var C=window.cancelAnimationFrame;var T={};var N=1;var L=0;function now(){return (window.performance&&performance.now)?performance.now():Date.now();}window.requestAnimationFrame=function(cb){var iv=window.__tkMinFrameInterval||0;if(iv<=0){return O.call(window,cb);}var id=N++;var d=Math.max(0,iv-(now()-L));T[id]=setTimeout(function(){delete T[id];L=now();cb(L);},d);return id;};window.cancelAnimationFrame=function(id){if(T[id]!==undefined){clearTimeout(T[id]);delete T[id];return;}if(C){C.call(window,id);}};}catch(e){}})();";

    /**
     * 文档开始时安装的 rAF hook。
     *
     * <p>必须在页面脚本执行<b>之前</b>装：SillyTavern 与多数扩展会把
     * {@code window.requestAnimationFrame} 缓存成局部引用（{@code const raf = ...}），
     * 若等 onPageFinished 才替换，页面早就拿着原始引用了，节流等于没装——
     * 这正是之前"改帧率没效果"的根因。</p>
     *
     * <p>hook 永远安装（即使当前不限帧），变量为 0 时原样透传，开销可忽略；
     * 之后改设置只改变量，立即对所有调用方生效。</p>
     */
    /** rAF hook 是否确实装进了当前页面（供报告展示，防止"设了没生效"却无感知）。 */
    private volatile boolean rafHookInstalled = false;
    /**
     * 主文档注入的熔断：连续失败 3 次就本次会话不再尝试，直接交还 WebKit。
     *
     * <p>注入是把主文档自己取回来再交回去，一旦某个环节出问题（服务端编码异常、
     * 超大文档、非 HTML），最坏结果是整页白屏或乱码。宁可退化成"帧率限制不生效"，
     * 也不能让页面打不开——所以加了这道闸。</p>
     */
    /**
     * 当前站点是否使用 SillyTavern 自己的账号系统（页面出现登录表单）。
     * 仅用于菜单文案，不参与任何认证决策——用户不该被迫先判断自己是哪种登录。
     */
    private volatile boolean loginModeNative = false;
    /** 首次检测完成后置位，避免页面每次刷新都刷新日志。 */
    private boolean loginModeProbed = false;

    /**
     * 已经提示过 Passkey 不可用的站点。
     *
     * <p>WebView 里 WebAuthn 要以应用身份参与（origin 是 apk-key-hash），
     * Cloudflare Access 这类第三方 RP 不认，assetlinks.json 也不由我们掌握，
     * 所以服务端只会拒绝。能做的只有把页面自己那句"不支持"翻译成人话，
     * 并指到备选登录方式；每个站点提示一次，别反复弹。</p>
     */
    private final Set<String> passkeyWarnedHosts = new HashSet<String>();

    /**
     * 只读页面文本，判断是不是页面自己已经声明了"不支持 Passkey"。
     *
     * <p>不做能力探测：WebView 里 PublicKeyCredential 对象通常存在，
     * isUserVerifyingPlatformAuthenticatorAvailable() 却为 false，
     * 各家判断逻辑不一致。页面既然已经把结论写在屏幕上，直接读它更准。</p>
     */
    private static final String PASSKEY_HINT_JS =
            "(function(){try{var t=(document.body&&document.body.innerText)||'';"
                    + "var p=/passkey|通行密钥|安全密钥/i.test(t);"
                    + "var u=/not support|doesn.t support|不支持|无法使用|不可用/i.test(t);"
                    + "return p&&u?'1':'0';}catch(e){return '0';}})()";

    private int injectFailStreak = 0;
    private volatile boolean injectDisabled = false;
    private static final int INJECT_FAIL_LIMIT = 3;

    /** JS 性能探针：rAF 计数出 FPS + PerformanceObserver 统计 long task。随注入脚本播种。 */
    private static final String PERF_PROBE_SEED = "(function(){try{if(window.__tkPerfSeeded)return;window.__tkPerfSeeded=1;window.__tkFps=0;window.__tkLongTasks=0;window.__tkLtMax=0;try{new PerformanceObserver(function(es){var a=es.getEntries();window.__tkLongTasks+=a.length;for(var i=0;i<a.length;i++){if(a[i].duration>(window.__tkLtMax||0)){window.__tkLtMax=a[i].duration;}}}).observe({entryTypes:['longtask']});}catch(e2){}function burst(){var f=0,t0=window.performance.now();(function loop(){f++;var el=window.performance.now()-t0;if(el<500){window.requestAnimationFrame(loop);}else{window.__tkFps=Math.round(f*1000/el);}})();}burst();window.setInterval(burst,3000);}catch(e){}})();";

    /**
     * 采集一次：帧计数、DOM 节点数、long task 累计、窗口内最长 long task、JS 堆、窗口毫秒数。
     * ltMax 用于定位"卡顿发生在哪一刻"——Java 侧超过 100ms 会单独写一条 W 日志。
     */
    private static final String PERF_PROBE_JS = "(function(){try{var f=window.__tkFps||0;var d=document.getElementsByTagName('*').length;var l=window.__tkLongTasks||0;var m=window.__tkLtMax||0;var h=(window.performance&&performance.memory)?performance.memory.usedJSHeapSize:0;window.__tkLtMax=0;return {fps:f,dom:d,lt:l,ltMax:Math.round(m),heap:h,ms:1000};}catch(e){return null}})()";

    private CacheManager cacheManager;
    private IdleController idleController;
    private final BridgeSession bridgeSession = new BridgeSession();
    private ReplyNotifier replyNotifier;
    private String replyScript = EMPTY;
    private PowerManager.WakeLock netWakeLock;
    private ValueCallback<Uri[]> filePathCallback;
    private boolean fileChooserMultiple;
    private Handler handler;
    private SharedPreferences prefs;
    private WebView webView;
    /** 承载 WebView 与挂机遮罩的根容器；状态栏/输入法留白都加在它身上。 */
    private FrameLayout contentRoot;
    /** 状态栏是否常显，供 insets 回调决定顶部留白。 */
    private boolean statusBarVisible;
    /**
     * 连续启动崩溃后的降级模式。
     *
     * <p>只跳过「不是非有不可」的外围功能：保活服务、镜像探测、性能监控、各种启动弹窗。
     * WebView、缓存拦截这些核心路径照常，否则用户进来也用不了。</p>
     */
    private boolean safeMode;
    /**
     * 自动修复模式：连安全模式都没救回来时，清掉网页缓存与登录状态再试。
     *
     * <p>放在创建 WebView 之前执行——如果崩溃正是坏掉的 WebView 数据引起的，
     * 先清再建才有意义；建完再清，崩的还是同一步。</p>
     */
    private boolean recoveryMode;
    /**
     * 主框架加载失败时贴在顶部的提示条。
     *
     * <p>没有它的时候，地址填错的人看到的就是一片白屏或系统错误页，界面上找不到任何
     * 可点的东西，很容易以为只能清除应用数据才能重来——群里已经有人这么反馈过。
     * 提示条直接给出「修改地址」入口，把这条路铺平。</p>
     */
    private View connectionBar;

    /** 以下字段在 UI 线程写、在 WebView 网络线程读，用 volatile 保证可见性。 */
    private volatile String userAgent = EMPTY;
    private volatile String authUser = EMPTY;
    private volatile String authPass = EMPTY;
    private volatile String serverUrl = EMPTY;
    /** 用户显式信任的明文 http origin：整体替换而不原地修改，配合 volatile 保证可见。 */
    private volatile Set<String> trustedHttpOrigins = Collections.emptySet();
    /** 允许在主框架里继续加载的第三方登录域名（含内置项），网络线程会并发读。 */
    private volatile Set<String> loginHosts = Collections.emptySet();
    /** 站外 http(s) 链接是否交给系统浏览器；关闭后一律留在 WebView。 */
    private volatile boolean openExternal = true;
    /** 上一次承接 window.open 的时间，用于节流，避免页面狂弹窗口时堆积临时 WebView。 */
    private long lastPopupMs;

    /**
     * 401 自动重试的窗口计数。
     *
     * <p>原来用单个布尔 {@code authRetried}：页面加载时主文档、插件脚本和图片会并发
     * 收到 401，第一个请求 proceed 后布尔置 true，其余请求全部被当成"密码错误"直接
     * 弹窗——即使凭据完全正确。改成时间窗口内允许一批并发重试，超过上限才提示。</p>
     */
    private static final long AUTH_RETRY_WINDOW_MS = 3000L;
    private static final int AUTH_RETRY_LIMIT = 12;
    private int authRetryCount = 0;
    private long authRetryWindowStart = 0L;
    private boolean authDialogShowing = false;
    private boolean webViewPaused = false;
    /** 当前是否处于 resumed 状态：决定渲染进程死亡时当场重建还是等回前台。 */
    private boolean activityResumed = false;
    /** 后台期间渲染进程被回收/崩溃，回到前台后需要重建 WebView。 */
    private boolean pendingWebViewRecovery = false;
    private long netWakeLockExpiry = 0L;
    /** 页面加载计时（onPageStarted -> onPageFinished）。 */
    private long pageStartMs = 0L;
    private String pageUrl = EMPTY;
    /** 主文档最近一次地址（导航开始与结束各更新一次），供 JS 接口做来源校验。 */
    private volatile String lastMainUrl = EMPTY;
    /** 本进程内累计的页面加载/完成次数。两者持续增长 = 页面在反复重载（不是进程重启）。 */
    private int pageStarts = 0;
    private int pageFinishes = 0;

    /** 重载风暴检测：60 秒窗口内的加载次数。 */
    private long reloadWindowStart = 0L;
    private int reloadsInWindow = 0;
    /** 冷启动只报一次，避免每次重载都打一条单调上涨的假"冷启动"。 */
    private boolean firstFinishLogged = false;
    /** 进程启动时刻（elapsedRealtime），用于算"点击图标到页面可见"的真实冷启动耗时。 */
    private long processStartMs = 0L;

    /** jsDelivr 加速探测结果（毫秒，-1 表示失败），供菜单显示。 */
    private volatile long jsdOfficialMs = -1;
    private volatile long jsdMirrorMs = -1;
    /** 当前生效线路：关 / 探测中 / 官方 / 镜像。 */
    private volatile String jsdActiveLine = "关";

    private View customView;
    private WebChromeClient.CustomViewCallback customViewCallback;

    private final Runnable heartbeatRunnable = new Runnable() {
        @Override
        public void run() {
            long t0 = System.nanoTime();
            injectScripts(MainActivity.this.webView);
            PerfMonitor.mark("heartbeat", System.nanoTime() - t0);
            if (MainActivity.this.handler != null) {
                MainActivity.this.handler.postDelayed(this, HEARTBEAT_INTERVAL_MS);
            }
        }
    };

    @Override
    protected void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        // 必须最先装：启动早期的崩溃同样要留堆栈，否则「打不开」永远是黑盒。
        CrashReporter.install(getApplicationContext());
        CrashReporter.markBoot(this);
        this.safeMode = CrashReporter.shouldUseSafeMode(this);
        this.recoveryMode = CrashReporter.shouldUseRecoveryMode(this);
        if (this.recoveryMode) {
            // 必须在 createWebView 与 CacheManager 构造之前：坏数据还没被读进内存
            CrashReporter.clearTransientData(this);
        }
        this.prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        reloadPrefs();
        PerfLog.init(this);
        PerfLog.setVerbose(this.prefs.getBoolean(PREF_VERBOSE_LOG, false));
        this.replyNotifier = new ReplyNotifier(this);
        try (InputStream in = getAssets().open("reply-notifications.js")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int n;
            while ((n = in.read(buffer)) != -1) {
                out.write(buffer, 0, n);
            }
            this.replyScript = new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            PerfLog.w(TAG, "reply notification hook unavailable");
        }
        try {
            // 进程 fork 时刻：与 onPageFinished 相减得到真实冷启动耗时
            this.processStartMs = Process.getStartElapsedRealtime();
        } catch (Throwable ignored) {
        }
        PerfLog.i(TAG, "onCreate sdk=" + Build.VERSION.SDK_INT
                + " server=" + TextKit.shortUrl(this.serverUrl));
        // 与 WebView 初始化并行的 DNS 预热，省掉首个请求的解析等待
        warmUpDns(this.serverUrl);
        this.cacheManager = new CacheManager(this);
        this.cacheManager.setCredentialOrigin(this.serverUrl);
        // 窗口装饰只影响观感（全屏、挖孔、状态栏、常亮）。任何一款 ROM 在这些调用上
        // 抛异常都不该让应用打不开——2.0.9 的启动闪退就是 getInsetsController 空指针。
        try {
            getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                    WindowManager.LayoutParams.FLAG_FULLSCREEN);
            applyCutoutMode();
            applyEdgeToEdge();
            applyStatusBarVisibility();
            applyKeepScreenOn(this.prefs.getBoolean(PREF_KEEP_SCREEN_ON, true));
        } catch (Throwable t) {
            PerfLog.w(TAG, "window tuning failed: " + t);
        }
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        this.handler = new Handler();
        this.idleController = new IdleController(this, this.handler, new IdleController.Listener() {
            @Override public void onApplied(int mode) {
                applyFrameRateLimit(effectiveFrameRate());
                // 进出黑屏挂机时同步状态栏：挂机一律隐藏，退出后恢复用户的选择
                applyStatusBarVisibility();
            }
            @Override public void onUnlocked() {
                setIdleMode(IDLE_OFF);
                Toast.makeText(MainActivity.this, "已解除挂机模式", Toast.LENGTH_SHORT).show();
            }
        });
        createWebView();
        handleReplyIntent(getIntent());
        if (this.safeMode) {
            PerfLog.w(TAG, "safe mode: skip service / probe / startup dialogs");
        }
        // jsDelivr 探测放到后台：未完成前镜像为 null，请求照常走官方，不阻塞首屏
        if (!this.safeMode) {
            probeJsdAccel();
        }
        this.handler.post(this.heartbeatRunnable);
        if (!this.safeMode && this.prefs.getBoolean(PREF_PERF_MONITOR, false)) {
            startPerfMonitor();
        }

        // 只在首次、且已经配好服务器时提示一次白名单；每次启动都跳系统设置页会打断使用，
        // 用户拒绝后反复跳更是纯骚扰。之后可从「调试与诊断」手动进入。
        if (!this.safeMode && !this.serverUrl.isEmpty()) {
            maybePromptBatteryOptimization();
        }
        if (!this.safeMode) {
            startKeepAliveService();
            maybeShowWhatsNew();
        } else {
            // 安全模式也要能退出来：界面能起来并稳定运行，就说明这次没踩到那个坑
            this.handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    showSafeModeDialog();
                }
            }, 1200L);
        }
        // 稳定运行 25 秒后清零崩溃连击，下次启动恢复正常
        this.handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                CrashReporter.markBootCompleted(MainActivity.this);
            }
        }, 25000L);
    }

    /** 安全模式说明：重点是告诉用户日志在哪，应用打不开也能取。 */
    private void showSafeModeDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(this.recoveryMode ? "已修复启动问题" : "已进入安全模式")
                .setMessage(this.recoveryMode
                        ? CrashReporter.recoveryMessage(this)
                        : CrashReporter.safeModeMessage(this))
                .setPositiveButton("知道了", null)
                .show();
    }

    /**
     * 升级后首次启动展示一次更新说明。
     *
     * <p>不能只靠 lastSeen 判断首次安装：这个键是 2.0.2 才加的，从旧版本升上来的用户
     * 第一次运行时读到的是默认值 0，会被误判成“刚装”。因此再用服务器地址兜底——
     * 已经配过服务器就说明是老用户，即使没有 lastSeen 记录也应该展示。</p>
     *
     * <p>真正的首次安装 serverUrl 为空，此时有「开始使用」引导，再叠一层更新说明只会
     * 打断配置流程，所以只记录版本、不弹窗。</p>
     */
    private void maybeShowWhatsNew() {
        if (this.prefs == null || this.handler == null) {
            return;
        }
        final int current = BuildConfig.VERSION_CODE;
        int last = this.prefs.getInt(PREF_LAST_SEEN_VERSION, 0);
        boolean returningUser = last > 0 || !this.serverUrl.isEmpty();
        // 先落盘再弹：即使弹窗期间进程被回收，也不会重复提示
        this.prefs.edit().putInt(PREF_LAST_SEEN_VERSION, current).apply();
        if (!returningUser || last >= current) {
            return;
        }
        this.handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                showWhatsNewDialog();
            }
        }, 900L);
    }

    /** 只列用户能感知的变化；技术细节留在 releases.json 和 README。 */
    private void showWhatsNewDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("已更新到 " + BuildConfig.VERSION_NAME)
                .setMessage("• 主菜单拆出「网络与账号」「显示设置」两页，服务器、登录都在第一页\n"
                        + "• 高级设置改名为「更新、调试与其他设置」，更新渠道与检查更新在这里\n"
                        + "• 新增站外链接开关，可改为在应用内打开\n"
                        + "• 同站子域不再外跳，云酒馆这类主域与租户分域部署也能在壳内登录\n"
                        + "• Cloudflare Access 提示不支持 Passkey 时，会说明原因并指向其他登录方式\n\n"
                        + "找不到某项时，先看「网络与账号」和「显示设置」，其余都在最后一个入口里。")
                .setPositiveButton("知道了", null)
                .setNeutralButton("查看指引", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        showGuideDialog();
                    }
                })
                .show();
    }

    /**
     * 内置使用指引：读取 assets/guide.html，离线、无 JS、无外部请求。
     *
     * <p>用独立 WebView 而不是复用主 WebView，避免污染酒馆页面的历史栈、Cookie 和
     * 缓存；关闭对话框时立即 destroy，防止渲染进程常驻。</p>
     */
    private void showGuideDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        final WebView guide = new WebView(this);
        guide.setBackgroundColor(0xFF0F1216);
        android.webkit.WebSettings ws = guide.getSettings();
        ws.setJavaScriptEnabled(false);
        ws.setDomStorageEnabled(false);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        int height = (int) (getResources().getDisplayMetrics().heightPixels * 0.72f);
        // AlertDialog 会重写自定义 View 的 LayoutParams，套一层固定高度的容器更稳
        FrameLayout holder = new FrameLayout(this);
        holder.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, height));
        holder.addView(guide, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        guide.loadUrl("file:///android_asset/guide.html");

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("使用指引")
                .setView(holder)
                .setPositiveButton("关闭", null)
                .create();
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                guide.destroy();
            }
        });
        dialog.show();
    }

    /**
     * 电池优化白名单：把本应用排除出 Doze/后台限制，否则息屏后 WebView 的定时器会被冻结。
     * 只自动跳一次，跳转失败（部分 ROM 没有该页面）退回应用详情页。
     */
    private void maybePromptBatteryOptimization() {
        PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        if (powerManager == null || powerManager.isIgnoringBatteryOptimizations(getPackageName())) {
            return;
        }
        if (this.prefs.getBoolean(PREF_BATTERY_PROMPTED, false)) {
            return;
        }
        this.prefs.edit().putBoolean(PREF_BATTERY_PROMPTED, true).apply();
        this.handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!isFinishing() && !isDestroyed()) {
                    openBatteryOptimizationSettings();
                }
            }
        }, 1500L);
    }

    /** 打开系统的电池优化设置；失败时退回本应用详情页。 */
    private void openBatteryOptimizationSettings() {
        try {
            Intent intent = new Intent("android.settings.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS");
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception e) {
            try {
                Intent fallback = new Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                fallback.setData(Uri.parse("package:" + getPackageName()));
                startActivity(fallback);
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 创建（或重建）WebView 并加载服务器地址。
     * 首次进入由 onCreate 调用；渲染进程被系统回收/崩溃后，
     * 由 onRenderProcessGone 的恢复路径再次调用重建（旧实例已销毁，不能复用）。
     */
    private void createWebView() {
        long t0 = System.nanoTime();
        WebView webView = new WebView(this);
        this.webView = webView;
        webView.setBackgroundColor(Color.parseColor("#18191c"));
        // 用 FrameLayout 承载 WebView：挂机黑屏遮罩要盖在它上面。
        // 重建 WebView 时容器一并重建（旧容器随 Activity 内容替换被丢弃）。
        FrameLayout container = new FrameLayout(this);
        container.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // 提示条先于挂机遮罩加入：挂机时遮罩要能把它盖住，不能让它黑屏上漏一条。
        buildConnectionBar(container);
        buildIdleOverlay(container);
        this.contentRoot = container;
        setContentView(container);
        installImeInsets(container);

        WebSettings settings = this.webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        // 配合 addJavascriptInterface 的防御：页面 JS 能拿到原生接口，
        // 就不能再让它顺手读到本地文件系统。默认值在新 WebView 上已关，这里显式钉死。
        try {
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setAllowFileAccessFromFileURLs(false);
            settings.setAllowUniversalAccessFromFileURLs(false);
        } catch (Exception ignored) {
        }
        try {
            settings.setGeolocationEnabled(false);
        } catch (Exception ignored) {
        }
        // UA 只取一次存字段：后台网络线程不允许再碰 WebView
        // 版本号取自 BuildConfig，与 build.gradle 单一来源，避免写死漂移
        this.userAgent = settings.getUserAgentString()
                + " Tavernium/" + BuildConfig.VERSION_NAME;
        settings.setUserAgentString(this.userAgent);
        // OAuth 常以 window.open 弹出授权页。默认关闭多窗口时脚本拿到的返回值是 null，
        // 多数前端会当成"被拦截"直接放弃，表现就是点了登录没反应。
        try {
            settings.setSupportMultipleWindows(true);
        } catch (Exception ignored) {
        }

        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(this.webView, true);
        this.webView.addJavascriptInterface(new WebAppInterface(this), "TavernKeep");
        this.webView.setWebViewClient(new TavernWebViewClient());
        this.webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView webView2, ValueCallback<Uri[]> valueCallback,
                                             WebChromeClient.FileChooserParams fileChooserParams) {
                if (MainActivity.this.filePathCallback != null) {
                    MainActivity.this.filePathCallback.onReceiveValue(null);
                }
                MainActivity.this.filePathCallback = valueCallback;
                Intent intent = fileChooserIntent(fileChooserParams);
                MainActivity.this.fileChooserMultiple = intent.getBooleanExtra(EXTRA_ALLOW_MULTIPLE, false);
                try {
                    MainActivity.this.startActivityForResult(intent, FILE_CHOOSER_REQUEST);
                    return true;
                } catch (Exception unused2) {
                    MainActivity.this.filePathCallback = null;
                    return false;
                }
            }

            @Override
            public void onShowCustomView(View view, WebChromeClient.CustomViewCallback callback) {
                MainActivity.this.showCustomView(view, callback);
            }

            /**
             * 承接 {@code window.open}：登录弹窗转到主页面，其余弹窗照旧不显示。
             *
             * <p>Android 里 onCreateWindow 拿不到目标地址，只能先塞一个临时 WebView 让它
             * 真正开始导航，再在 shouldOverrideUrlLoading 里判断去向。目标不是登录域名
             * 就直接拦下不加载——壳没有标签栏，"打开新窗口"本来也没有可展示的地方，
             * 只是别让它在后台偷偷跑流量。</p>
             */
            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture,
                                          Message resultMsg) {
                if (resultMsg == null
                        || !(resultMsg.obj instanceof WebView.WebViewTransport)) {
                    return false;
                }
                long now = SystemClock.elapsedRealtime();
                if (now - MainActivity.this.lastPopupMs < 1200L) {
                    return false;
                }
                MainActivity.this.lastPopupMs = now;
                final MainActivity host = MainActivity.this;
                final WebView proxy = new WebView(host);
                try {
                    proxy.getSettings().setJavaScriptEnabled(true);
                } catch (Throwable ignored) {
                }
                Runnable cleanup = new Runnable() {
                    @Override
                    public void run() {
                        try {
                            proxy.stopLoading();
                        } catch (Throwable ignored) {
                        }
                        try {
                            proxy.destroy();
                        } catch (Throwable ignored) {
                        }
                    }
                };
                final Runnable finish = cleanup;
                proxy.setWebViewClient(new WebViewClient() {
                    private boolean done;

                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                        if (done || request == null) {
                            return true;
                        }
                        done = true;
                        Uri target = request.getUrl();
                        String url = target == null ? EMPTY : target.toString();
                        if (UrlKit.isLoginHost(url, host.loginHosts)) {
                            PerfLog.i(TAG, "login popup -> main view: "
                                    + TextKit.shortUrl(url));
                            WebView main = host.webView;
                            if (main != null) {
                                main.loadUrl(url);
                            }
                        }
                        finish.run();
                        return true;
                    }
                });
                try {
                    ((WebView.WebViewTransport) resultMsg.obj).setWebView(proxy);
                    resultMsg.sendToTarget();
                } catch (Throwable t) {
                    finish.run();
                    return false;
                }
                // window.open 后由脚本写入内容时不会有可识别的地址，到点直接回收
                proxy.postDelayed(finish, 3000L);
                return true;
            }

            @Override
            public void onHideCustomView() {
                MainActivity.this.hideCustomView();
            }

            /**
             * 页面脚本报错一律记录：SillyTavern 的"卡片空白""图标变方框"通常只在这里留下痕迹，
             * 之前挂在性能监控开关后面，等于默认把最关键的线索丢了。
             *
             * <p>噪音控制交给两处：warn 级仅在性能监控开启时记，error 级无条件记；
             * 数量上限由 {@link PerfLog} 的有界队列兜底，日志风暴不会拖垮进程。</p>
             */
            @Override
            public boolean onConsoleMessage(ConsoleMessage message) {
                if (message == null) {
                    return false;
                }
                ConsoleMessage.MessageLevel level = message.messageLevel();
                if (level == ConsoleMessage.MessageLevel.ERROR) {
                    PerfLog.w("WebConsole", message.message()
                            + " @" + message.sourceId() + ":" + message.lineNumber());
                } else if (level == ConsoleMessage.MessageLevel.WARNING
                        && MainActivity.this.prefs.getBoolean(PREF_PERF_MONITOR, false)) {
                    PerfLog.d("WebConsole", message.message()
                            + " @" + message.sourceId() + ":" + message.lineNumber());
                }
                return false;
            }
        });
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                WebView.class.getMethod("setRendererPriorityPolicy", Integer.TYPE, Boolean.TYPE)
                        .invoke(this.webView, 2, true);
            } catch (Exception unused) {
            }
        }
        this.webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent2, String contentDisposition,
                                        String mimeType, long contentLength) {
                MainActivity.this.downloadToLocal(url, userAgent2, contentDisposition, mimeType);
            }
        });

        // 重建后常亮标志要重新贴到新 WebView 上（窗口级标志跨重建仍然有效）
        applyKeepScreenOn(this.prefs.getBoolean(PREF_KEEP_SCREEN_ON, true));
        // 帧率上限：窗口首选刷新率 + 页面侧 rAF 节流（挂机模式会进一步压低）
        applyFrameRateLimit(effectiveFrameRate());
        // 挂机黑屏属于内容视图级状态，重建 WebView 后要重新贴一遍
        applyIdleMode(idleMode());
        // 内核信息（包名 + 版本）写进报告，便于判断 WebView 是否过旧
        PerfMonitor.setWebViewInfo(describeWebViewEngine());

        if (this.serverUrl.isEmpty()) {
            this.webView.loadUrl("about:blank");
            this.handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    MainActivity.this.showOnboardingDialog();
                }
            }, 400L);
        } else {
            // 预设 HTTP Basic Auth 凭据：让 WebView 第一次请求就带上 Authorization 头，
            // 不等服务器返回 401 再 proceed()。跨境链路下省一次完整 RTT（实测 ~2.3s）。
            // realm 传 null 匹配任意 realm（SillyTavern 用 "SillyTavern"，但写死会随版本漂移）。
            preSeedHttpAuth();
            loadServerPage(this.webView, this.serverUrl);
        }
        long cost = System.nanoTime() - t0;
        PerfMonitor.mark("createWebView", cost);
        PerfLog.i(TAG, "createWebView done in " + (cost / 1_000_000L) + "ms url="
                + TextKit.shortUrl(this.serverUrl));
    }

    /**
     * 预设 HTTP Basic Auth 凭据到 WebView。
     *
     * <p>不做这一步时，WebView 的第一次请求不带 Authorization 头，服务器返回 401 才触发
     * {@link WebViewClient#onReceivedHttpAuthRequest}，然后 proceed() 再发一次带凭据的请求
     * ——跨境链路下要等两次完整 RTT（实测 ~2.3s，20:20:21 那次冷启动慢的主因）。</p>
     *
     * <p>{@code setHttpAuthUsernamePassword(host, null, user, pass)} 把凭据按 host 维度
     * 预存到 WebView 的 auth cache，realm 传 null 表示"匹配任意 realm"，这样后续同一 host
     * 的请求第一次就带上 Authorization 头，省掉 401-重试的往返。不持久化，只在当前进程
     * 有效，与 {@link #authUser} 等 SharedPreferences 里的源数据互不干扰。</p>
     */
    private void preSeedHttpAuth() {
        String user = this.authUser;
        String pass = this.authPass;
        if (user == null || user.isEmpty() || this.serverUrl == null || this.serverUrl.isEmpty()) {
            return;
        }
        try {
            String host = CacheManager.hostOf(this.serverUrl);
            if (host.isEmpty()) {
                return;
            }
            this.webView.setHttpAuthUsernamePassword(host, null, user, pass == null ? "" : pass);
            // 只记 host，绝不记录凭据
            PerfLog.i(TAG, "preseed http auth for " + host);
            PerfMonitor.count("auth.preseed");
        } catch (Exception e) {
            PerfLog.w(TAG, "preseed http auth failed: " + e);
        }
    }

    /**
     * 拉取主文档并在 {@code <head>} 后插入 rAF hook 脚本。
     *
     * <p>为什么必须这么做：页面（SillyTavern 与多数扩展）会把
     * {@code requestAnimationFrame} 缓存成局部引用，只有让 hook 在<b>页面任何脚本之前</b>
     * 执行，节流才真正生效。原生 WebView 没有 document-start 注入 API
     * （{@code addDocumentStartJavaScript} 属于 androidx.webkit），
     * 所以这里自己取回 HTML、插入脚本，再以<b>明文</b>交还给 WebView
     * （WebView 不会对拦截响应应用 Content-Encoding，交回压缩字节会渲染成乱码）。</p>
     *
     * <p>只在帧率限制生效时才走这条路径；否则返回 null，交还 WebKit 走它自己的
     * 缓存与流式解析，零影响。</p>
     */
    private WebResourceResponse fetchInjectedDocument(String url) {
        if (!UrlKit.isSameOrigin(url, this.serverUrl)) {
            return null;
        }
        HttpURLConnection conn = null;
        long t0 = System.nanoTime();
        try {
            // 关键：不要压缩。WebView 对 shouldInterceptRequest 返回的响应
            // 不会应用 Content-Encoding 头，若交回 gzip 字节会被当成文本渲染成乱码。
            conn = openServerConnection(url, this.userAgent);
            int code = conn.getResponseCode();
            storeResponseCookies(url, conn);
            if (code != 200) {
                PerfLog.d(TAG, "inject doc: HTTP " + code);
                return null;
            }
            String contentType = conn.getContentType();
            if (contentType == null || !contentType.toLowerCase(Locale.ROOT).contains("text/html")) {
                return null;
            }
            InputStream in = conn.getInputStream();
            String encoding = conn.getContentEncoding();
            if (encoding != null && encoding.toLowerCase(Locale.ROOT).contains("gzip")) {
                in = new java.util.zip.GZIPInputStream(in, 16384);
            }
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream(1 << 20);
            try {
                byte[] chunk = new byte[16384];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                    if (buf.size() > 8 * 1024 * 1024) {
                        // 异常大的文档：放弃注入，交还 WebKit
                        return null;
                    }
                }
            } finally {
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
            byte[] raw = buf.toByteArray();
            byte[] body = HtmlInjector.injectDocumentBytes(raw, contentType, frameRateScriptTag());
            if (body == null) {
                PerfLog.w(TAG, "inject doc: skipped (not html / empty)");
                return null;
            }
            String charset = HtmlInjector.charsetOf(contentType);
            PerfMonitor.count("html.inject");
            PerfMonitor.mark("html.inject", System.nanoTime() - t0);
            PerfLog.d(TAG, "inject doc ok " + raw.length + "B -> " + body.length + "B");
            // 明文交还：不加 Content-Encoding，WebView 会按 mimeType/charset 直接解析
            return CacheManager.withCors(new WebResourceResponse("text/html", charset,
                    new java.io.ByteArrayInputStream(body)));
        } catch (Exception e) {
            PerfLog.w(TAG, "inject doc failed: " + e);
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /** 只有主框架 GET 能安全地自己重取；POST 等表单提交必须交还 WebView。 */
    static boolean isInjectableDocumentRequest(WebResourceRequest request) {
        return request.isForMainFrame() && "GET".equalsIgnoreCase(request.getMethod());
    }

    /**
     * 以 WebView 的身份直连本服务器：UA、Basic 凭据与会话 Cookie 都带上，不压缩、不跟随跳转
     * （跳转可能去外站，凭据不能跟着走）。调用方须先确认 url 与服务器同源。
     */
    private HttpURLConnection openServerConnection(String url, String userAgent) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(20000);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestProperty("Accept-Encoding", "identity");
        if (userAgent != null && !userAgent.isEmpty()) {
            conn.setRequestProperty("User-Agent", userAgent);
        }
        String user = this.authUser;
        if (user != null && !user.isEmpty()) {
            String basic = Base64.encodeToString(
                    (user + ":" + (this.authPass == null ? "" : this.authPass))
                            .getBytes(StandardCharsets.UTF_8), 2);
            conn.setRequestProperty("Authorization", "Basic " + basic);
        }
        String cookie = CookieManager.getInstance().getCookie(url);
        if (cookie != null && !cookie.isEmpty()) {
            conn.setRequestProperty("Cookie", cookie);
        }
        return conn;
    }

    /** 自己取回的响应不经过 WebView 网络栈，Set-Cookie 要手动写回，否则会话续期会丢。 */
    private static void storeResponseCookies(String url, HttpURLConnection conn) {
        Map<String, List<String>> headers = conn.getHeaderFields();
        if (headers == null) {
            return;
        }
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey() != null && "Set-Cookie".equalsIgnoreCase(e.getKey()) && e.getValue() != null) {
                for (String value : e.getValue()) {
                    CookieManager.getInstance().setCookie(url, value);
                }
            }
        }
    }

    /** 请求是否与当前 SillyTavern 服务器同源（只对它做注入）。 */
    private boolean sameServerOrigin(String url) {
        return UrlKit.isSameOrigin(url, this.serverUrl);
    }

    /** 当前帧率对应的 &lt;script&gt; 标签（含 rAF hook 与节流间隔）。 */
    private String frameRateScriptTag() {
        return "<script>" + FRAME_RATE_HOOK_JS
                + "window.__tkMinFrameInterval=" + frameIntervalMs(effectiveFrameRate())
                + ";</script>";
    }

    /** 当前帧率对应的注入串（hook + 变量），低版本与兜底注入共用。 */
    private String frameRateJs() {
        int intervalMs = frameIntervalMs(effectiveFrameRate());
        if (intervalMs <= 0) {
            return "window.__tkMinFrameInterval=0;";
        }
        return FRAME_RATE_HOOK_JS + "window.__tkMinFrameInterval=" + intervalMs + ";";
    }

    /** 把心跳、网络生命周期、下载与错误脚本合并为一次 evaluateJavascript，减少跨进程 IPC。 */
    private void injectScripts(WebView target) {
        if (target == null) {
            return;
        }
        long t0 = System.nanoTime();
        try {
            String token = this.bridgeSession.tokenFor(target.getUrl(), this.serverUrl);
            if (token.isEmpty()) {
                return;
            }
            // 原生桥存在于所有 frame；只有同源顶层文档取得闭包内的本页凭证。
            StringBuilder js = new StringBuilder("(function(raw,token){")
                    .append("if(window.top!==window||location.origin!=='")
                    .append(UrlKit.originOf(this.serverUrl)).append("')return;")
                    .append("var bridge={noteNetActivity:function(){raw.noteNetActivity(token);},")
                    .append("netIdle:function(){if(raw.netIdle)raw.netIdle(token);},")
                    .append("saveBlob:function(n,m,b){raw.saveBlob(token,n,m,b);},")
                    .append("replyReady:function(e){raw.replyReady(token,e);}};")
                    .append(INJECT_JS);
            if (this.prefs.getBoolean(PREF_REPLY_NOTIFICATIONS, false)) {
                js.append(this.replyScript);
            }
            // 始终装 hook（幂等）：变量为 0 时原样透传。这样改帧率只需改变量，
            // 对页面已缓存的 rAF 引用同样生效。
            js.append(FRAME_RATE_HOOK_JS)
                    .append("window.__tkMinFrameInterval=")
                    .append(frameIntervalMs(effectiveFrameRate())).append(';');
            // 性能监控开启时把 JS 探针种子拼进同一次 IPC，不额外增加跨进程调用
            if (this.prefs.getBoolean(PREF_PERF_MONITOR, false)) {
                js.append(PERF_PROBE_SEED);
            }
            js.append("})(window.TavernKeep,'").append(token).append("');");
            target.evaluateJavascript(js.toString(), null);
        } catch (Exception e) {
            Log.w(TAG, "inject failed", e);
        }
        PerfMonitor.mark("injectScripts", System.nanoTime() - t0);
    }

    private void reloadPrefs() {
        if (this.prefs == null) {
            return;
        }
        this.authUser = this.prefs.getString(PREF_USER, EMPTY);
        this.authPass = this.prefs.getString(PREF_PASS, EMPTY);
        this.serverUrl = this.prefs.getString(PREF_SERVER_URL, DEFAULT_SERVER_URL);
        this.openExternal = this.prefs.getBoolean(PREF_OPEN_EXTERNAL, true);
        reloadTrustedOrigins();
        reloadLoginHosts();
        if (this.cacheManager != null) {
            this.cacheManager.setCredentialOrigin(this.serverUrl);
        }
    }

    /**
     * 读取用户手动信任的明文 origin。
     *
     * <p>{@link SharedPreferences#getStringSet} 返回的集合不保证可修改，也不保证
     * 后续读取稳定，所以复制一份再包成不可变集合——这份数据会被 WebView 网络线程
     * 并发读取，整体替换比原地修改安全。</p>
     */
    private void reloadTrustedOrigins() {
        Set<String> stored = this.prefs == null ? null : this.prefs.getStringSet(PREF_TRUSTED_HTTP, null);
        this.trustedHttpOrigins = (stored == null || stored.isEmpty())
                ? Collections.<String>emptySet()
                : Collections.unmodifiableSet(new HashSet<>(stored));
    }

    /**
     * 重新计算登录域名集合：内置项 + 用户自建项。
     *
     * <p>内置项不写进偏好，这样以后加新域名时老用户也能自动获得；用户项单独存，
     * 删掉某项时只需要动自己的那份，不会把内置项一起删没。</p>
     */
    private void reloadLoginHosts() {
        Set<String> merged = new HashSet<>();
        for (String h : DEFAULT_LOGIN_HOSTS) {
            String n = UrlKit.normalizeLoginHost(h);
            if (!n.isEmpty()) {
                merged.add(n);
            }
        }
        for (String h : customLoginHosts()) {
            String n = UrlKit.normalizeLoginHost(h);
            if (!n.isEmpty()) {
                merged.add(n);
            }
        }
        this.loginHosts = Collections.unmodifiableSet(merged);
    }

    /** 用户自己添加的登录域名（原始文本，未归一化），用于设置界面展示。 */
    private Set<String> customLoginHosts() {
        Set<String> stored = this.prefs == null ? null : this.prefs.getStringSet(PREF_LOGIN_HOSTS, null);
        return (stored == null || stored.isEmpty())
                ? Collections.<String>emptySet()
                : new HashSet<>(stored);
    }

    /**
     * 按文档来源开关原生桥。
     *
     * <p>允许登录页在壳内加载之后，非服务器页面也会进入这个 WebView。虽然接口方法本身
     * 都带 token 校验，但"第三方页面根本看不到 window.TavernKeep"才是干净的做法——
     * 少一层可被探测的攻击面，也省得以后新增方法时忘了加校验。</p>
     */
    private void setBridgeEnabled(WebView webView, boolean enabled) {
        if (webView == null) {
            return;
        }
        try {
            if (enabled) {
                webView.addJavascriptInterface(new WebAppInterface(this), "TavernKeep");
            } else {
                webView.removeJavascriptInterface("TavernKeep");
            }
        } catch (Throwable ignored) {
        }
    }

    /** 地址是否可加载：默认策略放行，或用户显式信任过的明文 origin。 */
    private boolean isAllowedServerAddress(String url) {
        return UrlKit.isAllowedServerUrl(url, this.trustedHttpOrigins);
    }

    /** 记住一个用户确认过的明文 origin；返回 true 表示新增成功。 */
    private boolean rememberTrustedOrigin(String url) {
        String origin = UrlKit.originOf(url);
        if (origin.isEmpty()) {
            return false;
        }
        Set<String> next = new HashSet<>(this.trustedHttpOrigins);
        if (!next.add(origin)) {
            return false;
        }
        this.trustedHttpOrigins = Collections.unmodifiableSet(next);
        this.prefs.edit().putStringSet(PREF_TRUSTED_HTTP, new HashSet<>(next)).apply();
        PerfLog.i(TAG, "trusted http origin: " + origin);
        return true;
    }

    private void forgetTrustedOrigin(String origin) {
        if (origin == null || origin.isEmpty()) {
            return;
        }
        Set<String> next = new HashSet<>(this.trustedHttpOrigins);
        if (!next.remove(origin)) {
            return;
        }
        this.trustedHttpOrigins = Collections.unmodifiableSet(next);
        this.prefs.edit().putStringSet(PREF_TRUSTED_HTTP, new HashSet<>(next)).apply();
    }

    private void clearTrustedOrigins() {
        this.trustedHttpOrigins = Collections.<String>emptySet();
        this.prefs.edit().remove(PREF_TRUSTED_HTTP).apply();
    }

    /** 同时检查持久化的旧地址和新输入，避免只有设置界面做了限制。 */
    private void loadServerPage(WebView target, String url) {
        if (target == null) return;
        if (isAllowedServerAddress(url)) {
            target.loadUrl(url);
            return;
        }
        target.loadUrl("about:blank");
        Toast.makeText(this, SERVER_URL_HELP, Toast.LENGTH_LONG).show();
        if (this.handler != null) {
            this.handler.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!isFinishing() && !isDestroyed()) showServerDialog();
                }
            }, 400L);
        }
    }

    /**
     * 挖孔屏适配。
     *
     * <p>全屏窗口如果从不声明 cutout 模式，Android 9+ 按 {@code NEVER} 处理：内容不进入
     * 挖孔区，系统把整条状态栏区域填成黑条。用户在 ROM 里选了"显示前置摄像头"时，
     * 系统不再帮忙遮挡，黑条就完整暴露出来，表现为屏幕上端一大块区域什么都不显示。</p>
     *
     * <p>默认 {@code SHORT_EDGES}：竖屏内容延伸到上下短边，挖孔两侧也能显示内容，
     * 只有物理孔位本身遮挡一小块。另留两档给不同 ROM 兜底——ALWAYS 连横屏长边一起铺满，
     * NEVER 则回到旧行为。</p>
     */
    private void applyCutoutMode() {
        if (Build.VERSION.SDK_INT < 28) {
            // Android 8.1 及以前没有 DisplayCutout 概念，窗口本来就是完整矩形。
            return;
        }
        int mode = this.prefs == null
                ? CUTOUT_ADAPTIVE
                : this.prefs.getInt(PREF_CUTOUT_MODE, CUTOUT_ADAPTIVE);
        int cutout;
        switch (mode) {
            case CUTOUT_ALWAYS:
                // ALWAYS 是 API 30 才加的常量；28/29 上退回短边延伸，
                // 语义最接近，也不会让旧系统收到不认识的枚举值。
                cutout = Build.VERSION.SDK_INT >= 30
                        ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                        : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                break;
            case CUTOUT_NEVER:
                cutout = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER;
                break;
            default:
                cutout = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        Window window = getWindow();
        if (window == null) {
            return;
        }
        WindowManager.LayoutParams lp = window.getAttributes();
        if (lp.layoutInDisplayCutoutMode == cutout) {
            return;
        }
        lp.layoutInDisplayCutoutMode = cutout;
        window.setAttributes(lp);
        // 反馈"还是有黑边"时，这条日志能区分是档位没设上、还是窗口没铺满。
        PerfLog.i(TAG, "cutout=" + cutout + " sdk=" + Build.VERSION.SDK_INT);
    }

    /**
     * 让内容真正铺到系统栏下面。
     *
     * <p>{@code FLAG_FULLSCREEN} 只是把状态栏藏起来，窗口仍然按"稳定插入区"布局：状态栏
     * 消失后系统依旧保留那条高度的空白，于是顶部露出窗口背景色（#18191c），看起来就是
     * 一条黑边。挖孔屏上这条黑边还叠加了 cutout 安全区，视觉上更明显。</p>
     *
     * <p>{@code setDecorFitsSystemWindows(false)}（API 30+）等价于旧版的
     * {@code LAYOUT_FULLSCREEN | LAYOUT_HIDE_NAVIGATION}：告诉系统不要再给根视图加
     * padding，内容自己负责。只声明 cutout 模式而不做这一步，挖孔屏依旧会留黑边。</p>
     */
    private void applyEdgeToEdge() {
        Window window = getWindow();
        if (window == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
        } else {
            View decor = window.getDecorView();
            // 只铺到导航栏；状态栏方向交给 applyStatusBarVisibility 决定是否 LAYOUT_FULLSCREEN
            decor.setSystemUiVisibility(decor.getSystemUiVisibility()
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    /**
     * 根视图不再 fit system windows 之后，系统不会为了输入法缩小窗口，键盘会直接盖住
     * 页面底部的输入框。这里把 IME 高度换算成底部 padding，交给 WebView 重新布局。
     *
     * <p>只在 API 30+ 生效：更早的系统仍然走 {@code adjustResize}，重复处理会让页面
     * 被顶两次。</p>
     */
    private void installImeInsets(final View root) {
        if (root == null || Build.VERSION.SDK_INT < 30) {
            return;
        }
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View view, WindowInsets insets) {
                int ime = 0;
                int nav = 0;
                int top = 0;
                try {
                    ime = insets.getInsets(WindowInsets.Type.ime()).bottom;
                    nav = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
                    if (statusBarVisible) {
                        // 状态栏常显时内容从栏下开始；挖孔屏上状态栏 inset 可能比孔浅，
                        // 取两者较大值，避免时间显示在孔里、正文压到孔下面。
                        int status = insets.getInsets(WindowInsets.Type.statusBars()).top;
                        int cutout = insets.getInsets(WindowInsets.Type.displayCutout()).top;
                        top = Math.max(status, cutout);
                    }
                } catch (Throwable ignored) {
                }
                // 键盘没弹出时也要给手势条留高度，否则页面最底部的输入框会压在
                // 导航条下面点不到。键盘弹出后 IME 通常比导航栏高，取两者最大值即可。
                int bottom = Math.max(ime, nav);
                if (view.getPaddingTop() != top || view.getPaddingBottom() != bottom) {
                    view.setPadding(view.getPaddingLeft(), top,
                            view.getPaddingRight(), bottom);
                }
                return insets;
            }
        });
    }

    /**
     * 顶部状态栏常显开关。
     *
     * <p>默认仍是沉浸全屏（状态栏隐藏）。打开后恢复系统状态栏，时间、电量、信号随看随有；
     * 因为窗口已经 edge-to-edge，状态栏会浮在内容上方，所以由 {@link #installImeInsets}
     * 按状态栏高度给根视图加顶部留白，页面不会被时间挡住。</p>
     */
    /**
     * 取系统栏控制器；拿不到就返回 null，绝不把启动流程带崩。
     *
     * <p>Android 16 上 {@code PhoneWindow#getInsetsController()} 直接解引用内部 mDecor：
     * {@code DecorView.getWindowInsetsController() on a null object reference}。
     * 而 onCreate 早期还没 setContentView，decor 尚未安装，取控制器就是空指针，
     * 整个 Activity 起不来——更糟的是每次启动都走同一条路，用户只能清数据。</p>
     *
     * <p>先 {@link Window#getDecorView()} 强制安装 decor，再取控制器；仍失败就放弃这次
     * 状态栏调整，交给系统默认行为。全屏观感可以让步，启动不能。</p>
     */
    private WindowInsetsController insetsController() {
        Window window = getWindow();
        if (window == null) {
            return null;
        }
        try {
            window.getDecorView();
            return window.getInsetsController();
        } catch (Throwable t) {
            PerfLog.w(TAG, "insets controller unavailable: " + t);
            return null;
        }
    }

    private void applyStatusBarVisibility() {
        Window window = getWindow();
        if (window == null) {
            return;
        }
        boolean show = this.prefs != null
                && this.prefs.getBoolean(PREF_SHOW_STATUS_BAR, false)
                // 防烧屏挂机要求整屏零发光。状态栏是系统画的，黑屏遮罩盖不到它，
                // 常显时那几个白色图标会一直亮着，正好是最容易烧出残影的位置。
                // 所以挂机期间无条件隐藏，退出挂机后再按用户设置恢复。
                && !isBurnInIdle();
        this.statusBarVisible = show;
        if (show) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController controller = insetsController();
                if (controller != null) {
                    controller.show(WindowInsets.Type.statusBars());
                }
            } else {
                View decor = window.getDecorView();
                // 深色背景配白色图标：显式清掉 LIGHT_STATUS_BAR，避免 ROM 默认给深色图标；
                // 同时去掉 LAYOUT_FULLSCREEN，让系统按状态栏高度把内容挤下来。
                decor.setSystemUiVisibility((decor.getSystemUiVisibility()
                        & ~View.SYSTEM_UI_FLAG_FULLSCREEN
                        & ~View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR)
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            }
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController controller = insetsController();
                if (controller != null) {
                    controller.hide(WindowInsets.Type.statusBars());
                }
            } else {
                View decor = window.getDecorView();
                decor.setSystemUiVisibility(decor.getSystemUiVisibility()
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
            }
        }
        if (this.contentRoot != null) {
            // 切换后系统不会主动重发一次 insets，手动请求，顶部留白才会立刻更新
            this.contentRoot.requestApplyInsets();
        }
    }

    /** 菜单里点一下就在「常显 / 隐藏」之间切换，立即生效，不需要重启。 */
    private void toggleStatusBar() {
        boolean show = !this.prefs.getBoolean(PREF_SHOW_STATUS_BAR, false);
        this.prefs.edit().putBoolean(PREF_SHOW_STATUS_BAR, show).apply();
        applyStatusBarVisibility();
        Toast.makeText(this, show ? "状态栏已常显，下拉通知栏不受影响"
                : "状态栏已隐藏，回到沉浸全屏", Toast.LENGTH_SHORT).show();
    }

    /**
     * 屏幕常亮开关。旧代码只在 WebView 上生效，窗口的 FLAG_KEEP_SCREEN_ON 从未被清除，
     * 导致菜单里关掉"屏幕常亮"后屏幕依然不灭 —— 这是最直接的一处电量/CPU 浪费。
     */
    private void applyKeepScreenOn(boolean keepOn) {
        WebView wv = this.webView;
        if (wv != null) {
            wv.setKeepScreenOn(keepOn);
        }
        Window window = getWindow();
        if (window == null) {
            return;
        }
        if (keepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    /** 当前 WebView 内核的包名与版本（API 26+ 提供查询）。 */
    private String describeWebViewEngine() {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                android.content.pm.PackageInfo pi = WebView.getCurrentWebViewPackage();
                if (pi != null) {
                    return pi.packageName + " " + pi.versionName;
                }
            }
        } catch (Exception ignored) {
        }
        return "unknown";
    }

    /** 帧率上限 -> rAF 最小帧间隔（毫秒）；0 表示不限制。 */
    private static int frameIntervalMs(int fps) {
        return fps > 0 ? 1000 / fps : 0;
    }

    /**
     * 当前屏幕刷新率（Hz）。取不到时按 60 兜底。
     *
     * <p>用于给帧率档位做"是否超过屏幕"的标注：60Hz 屏选 120fps 是无效设置，
     * 系统会把实际帧率钳回 60，但旧 UI 不提示，容易让人以为设了没用或设错了。</p>
     */
    private float refreshRateHz() {
        try {
            android.view.Display display = getWindowManager().getDefaultDisplay();
            float hz = display == null ? 0f : display.getRefreshRate();
            return hz > 1f ? hz : 60f;
        } catch (Exception e) {
            return 60f;
        }
    }

    /**
     * 生成档位标签：给超过屏幕刷新率的档位追加"不会生效"提示。
     * 保留该档位（不隐藏），否则跨设备迁移过来的旧设置会找不到当前值。
     */
    static String[] frameRateLabelsFor(float screenHz) {
        String[] out = new String[FRAME_RATE_LABELS.length];
        int screen = Math.round(screenHz > 1f ? screenHz : 60f);
        for (int i = 0; i < FRAME_RATE_LABELS.length; i++) {
            int fps = FRAME_RATE_OPTIONS[i];
            // 留 1Hz 容差：59.94Hz 之类的实测值不应把 60fps 档判成超屏
            if (fps > 0 && fps > screen + 1) {
                out[i] = FRAME_RATE_LABELS[i] + " · 屏幕仅 " + screen + "Hz";
            } else {
                out[i] = FRAME_RATE_LABELS[i];
            }
        }
        return out;
    }

    private static String frameRateLabel(int fps) {
        for (int i = 0; i < FRAME_RATE_OPTIONS.length; i++) {
            if (FRAME_RATE_OPTIONS[i] == fps) {
                return FRAME_RATE_LABELS[i];
            }
        }
        return fps <= 0 ? FRAME_RATE_LABELS[0] : fps + " fps（自定义）";
    }

    /**
     * 应用帧率上限，两边一起做：
     * <ol>
     *   <li>窗口首选刷新率（API 23+）：让系统挑匹配的显示模式，在 90/120Hz 屏上降低显示与合成功耗。
     *       注意系统帧率 API（Surface.setFrameRate / View.setRequestedFrameRate）只是"意向提示"，
     *       官方明确说明<b>不会产生帧率节流、不影响渲染管线</b>，因此不能指望它省 CPU；
     *       且它们分别是 API 30+/35+ 且需要 Surface，这里不用。</li>
     *   <li>页面侧 rAF 节流：真正减少每帧的 JS 回调、布局与绘制——这才是 CPU 大头，全版本生效。</li>
     * </ol>
     * 0 表示恢复系统默认（不节流）。改设置即时生效，无需重载页面。
     */
    private void applyFrameRateLimit(int fps) {
        PerfMonitor.setFrameRateLimit(fps);
        Window window = getWindow();
        if (window != null) {
            try {
                WindowManager.LayoutParams lp = window.getAttributes();
                lp.preferredRefreshRate = fps > 0 ? fps : 0.0f;
                window.setAttributes(lp);
            } catch (Exception ignored) {
            }
        }
        WebView wv = this.webView;
        if (wv == null) {
            return;
        }
        int intervalMs = frameIntervalMs(fps);
        try {
            if (intervalMs > 0) {
                // hook 是幂等的，已装过则只更新间隔变量，当场生效
                wv.evaluateJavascript(FRAME_RATE_HOOK_JS
                        + "window.__tkMinFrameInterval=" + intervalMs + ";", null);
            } else {
                wv.evaluateJavascript("window.__tkMinFrameInterval=0;", null);
            }
        } catch (Exception ignored) {
        }
    }

    // ---------------- 挂机模式（黑屏遮罩） ----------------

    /** 当前挂机模式：IDLE_OFF / IDLE_NORMAL / IDLE_BURNIN。 */
    private int idleMode() {
        return IdleController.readMode(this.prefs);
    }

    private boolean isIdleMode() {
        return idleMode() != IDLE_OFF;
    }

    /** 只有"防烧屏挂机"才用黑屏遮罩；普通挂机保持画面可见，仅锁帧。 */
    private boolean isBurnInIdle() {
        return idleMode() == IDLE_BURNIN;
    }

    /** 切换到指定挂机模式并立即生效。 */
    private void setIdleMode(int mode) {
        if (this.prefs != null) {
            this.prefs.edit().putInt(PREF_IDLE_MODE, mode).apply();
        }
        applyIdleMode(mode);
    }

    /** 实际生效的帧率上限：挂机时压到 {@link #IDLE_FPS}，但不会抬高用户原本更低的设置。 */
    int effectiveFrameRate() {
        return effectiveFrameRate(this.prefs == null ? 0 : this.prefs.getInt(PREF_FRAME_RATE, 0),
                isIdleMode());
    }

    /** 纯函数版本（便于单测）：base=用户设置，idle=挂机模式是否开启。 */
    static int effectiveFrameRate(int base, boolean idle) {
        if (!idle) {
            return base;
        }
        return base <= 0 ? IDLE_FPS : Math.min(base, IDLE_FPS);
    }

    /**
     * 构建黑屏遮罩，覆盖在 WebView 之上。
     *
     * <p>为什么用"黑屏"而不是降亮度/微移：OLED 屏上纯黑像素不发光，等于物理断电——
     * 省电与防烧屏一次到位，且不依赖系统亮度权限。挂机时同时把 WebView 设为
     * INVISIBLE，渲染进程不再合成帧（画面没人看），CPU/GPU 才真正降下来。</p>
     *
     * <p>提示计时和上滑手势由 IdleController 处理，Activity 负责生命周期转发。</p>
     */
    /**
     * 构建黑屏遮罩（挂在 WebView 之上）。
     *
     * <p>进入后<b>立即全黑、零像素发光</b>：OLED 上黑像素不发光，等于物理断电，
     * 既省电又彻底不烧屏。提示文字只在触摸时亮起，5 秒后自动熄灭——
     * 长期挂机时屏幕上没有任何一帧画面，也不会有固定位置长期点亮。</p>
     *
     * <p>解锁参考 iQOO 游戏空间：按住屏幕<b>向上滑</b>过阈值即解除，无需先点击。
     * 阈值取屏高 22%（不低于 200dp），单点或小幅滑动不会误触。</p>
     */
    private void buildIdleOverlay(FrameLayout container) {
        if (this.idleController != null) this.idleController.buildIdleOverlay(container);
    }

    /**
     * 构建主框架加载失败的提示条。
     *
     * <p>只在最上层文档加载失败时出现：图片、脚本这类子资源失败是常态，每次都提示只会变成噪音。
     * 「修改地址」复用已有的服务器对话框（里面预填当前地址），「重试」重新加载当前地址。</p>
     */
    private void buildConnectionBar(FrameLayout container) {
        float density = getResources().getDisplayMetrics().density;
        int side = (int) (density * 12.0f);
        int vertical = (int) (density * 10.0f);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.parseColor("#2b1f1f"));
        bar.setPadding(side, vertical, side, vertical);
        bar.setVisibility(View.GONE);

        TextView label = new TextView(this);
        label.setText("连不上服务器");
        label.setTextColor(Color.parseColor("#f0e4e4"));
        label.setTextSize(13.0f);
        label.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        bar.addView(label);

        TextView fix = new TextView(this);
        fix.setText("修改地址");
        fix.setTextColor(Color.parseColor("#9cc4ff"));
        fix.setTextSize(13.0f);
        fix.setPadding(side, vertical / 2, side, vertical / 2);
        fix.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showServerDialog();
            }
        });
        bar.addView(fix);

        TextView retry = new TextView(this);
        retry.setText("重试");
        retry.setTextColor(Color.parseColor("#9cc4ff"));
        retry.setTextSize(13.0f);
        retry.setPadding(vertical, vertical / 2, 0, vertical / 2);
        retry.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideConnectionBar();
                if (webView != null) {
                    webView.reload();
                }
            }
        });
        bar.addView(retry);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP;
        container.addView(bar, lp);
        this.connectionBar = bar;
    }

    private void showConnectionBar() {
        if (this.connectionBar != null) {
            this.connectionBar.setVisibility(View.VISIBLE);
        }
    }

    private void hideConnectionBar() {
        if (this.connectionBar != null) {
            this.connectionBar.setVisibility(View.GONE);
        }
    }

    /**
     * 页面自己写着"不支持 Passkey"时，说清楚原因并指到备选登录方式。
     *
     * <p>WebView 里的 WebAuthn 需要应用与 RP 域名双向关联（assetlinks.json），
     * 第三方站点不会为我们的签名做声明，所以 Passkey 在应用内没有可用路径——
     * 这不是配置问题，改 UA 或开开关都绕不过去。用户卡在这一屏时最需要的是
     * "怎么回事"和"下一步点哪"，而不是一句英文的 not supported。</p>
     *
     * <p>只对登录域名生效：普通页面里同时出现 passkey 和不支持，多半是文档。
     * 延迟一秒再读，给 SPA 留出渲染时间。</p>
     */
    private void maybeWarnUnsupportedPasskey(WebView view, String url) {
        if (view == null || url == null || !url.startsWith("https://")) {
            return;
        }
        if (!UrlKit.isLoginHost(url, this.loginHosts)) {
            return;
        }
        String host;
        try {
            host = Uri.parse(url).getHost();
        } catch (Exception e) {
            return;
        }
        if (host == null || host.isEmpty() || this.passkeyWarnedHosts.contains(host)) {
            return;
        }
        final WebView target = view;
        final String pageHost = host;
        Runnable probe = new Runnable() {
            @Override
            public void run() {
                probePasskeyHint(target, pageHost);
            }
        };
        // 两次：慢网或 SPA 在首次检查时还没把提示渲染出来，第二次补上
        this.handler.postDelayed(probe, 1200L);
        this.handler.postDelayed(probe, 3200L);
    }

    private void probePasskeyHint(WebView target, String pageHost) {
        if (isFinishing() || isDestroyed() || this.passkeyWarnedHosts.contains(pageHost)) {
            return;
        }
        String now = target.getUrl();
        if (now == null || !now.contains(pageHost)) {
            return;
        }
        try {
            target.evaluateJavascript(PASSKEY_HINT_JS, new ValueCallback<String>() {
                @Override
                public void onReceiveValue(String value) {
                    // evaluateJavascript 回传的是 JSON 字面量，字符串会带引号
                    if (!"\"1\"".equals(value) || passkeyWarnedHosts.contains(pageHost)) {
                        return;
                    }
                    passkeyWarnedHosts.add(pageHost);
                    PerfLog.w(TAG, "passkey unsupported page: " + pageHost);
                    showPasskeyHint(pageHost);
                }
            });
        } catch (Exception ignored) {
        }
    }

    private void showPasskeyHint(String host) {
        new AlertDialog.Builder(this)
                .setTitle("Passkey 登录用不了")
                .setMessage("「" + host + "」要求用 Passkey 验证，应用内嵌的网页调不起指纹或面容，"
                        + "所以会一直提示不支持。\n\n"
                        + "改点页面上的「Back to sign in」或「Sign in another way」，"
                        + "用邮箱验证码、Google 或其他方式登录即可。\n\n"
                        + "如果这个站点只开了 Passkey，需要站点管理员在 Cloudflare Access 里放开"
                        + "其他登录方式——这一项在应用内改不了。")
                .setPositiveButton("知道了", null)
                .setNeutralButton("换一种登录方式", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        clickPasskeyAlternative();
                    }
                })
                .show();
    }

    /**
     * 帮用户点一下页面上的"返回登录 / 换一种方式"。
     *
     * <p>只按文本精确匹配这几句，不做模糊查找，宁可点不到让用户自己点，
     * 也不要在登录页上误触别的按钮。</p>
     */
    private void clickPasskeyAlternative() {
        WebView wv = this.webView;
        if (wv == null) {
            return;
        }
        final String js = "(function(){try{"
                + "var els=document.querySelectorAll('a,button,[role=button]');"
                + "for(var i=0;i<els.length;i++){"
                + "var t=(els[i].innerText||'').replace(/\\s+/g,' ').trim();"
                + "if(/^(back to sign in|sign in another way|don.t have a passkey.*)$/i.test(t)){"
                + "els[i].click();return '1';}}"
                + "return '0';}catch(e){return '0';}})()";
        try {
            wv.evaluateJavascript(js, new ValueCallback<String>() {
                @Override
                public void onReceiveValue(String value) {
                    if (!"\"1\"".equals(value)) {
                        Toast.makeText(MainActivity.this,
                                "没找到切换入口，请手动点页面上的 Back to sign in",
                                Toast.LENGTH_LONG).show();
                    }
                }
            });
        } catch (Exception e) {
            Toast.makeText(this, "请手动点页面上的 Back to sign in",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void recalcIdleUnlockDistance() {
        if (this.idleController != null) this.idleController.recalcIdleUnlockDistance();
    }

    private void applyIdleMode(int mode) {
        if (this.idleController != null) this.idleController.applyIdleMode(mode, this.webView);
    }

    private void showSlowHostDialog() {
        CacheManager cm = this.cacheManager;
        String[] hosts = cm == null ? new String[0] : cm.slowHostList();
        StringBuilder msg = new StringBuilder();
        if (hosts.length == 0) {
            msg.append("当前没有记录。\n\n规则：某个域名预取时超时/连不上，")
                    .append("或者「文件很小却耗时超过 4 秒」，就会被记入名单；")
                    .append("此后 ").append(CacheManager.slowHostTimeoutMinutes())
                    .append(" 分钟内对它的请求直接快速失败，不再让页面干等 TCP 超时。");
        } else {
            msg.append("以下域名被判定为不可达，其子资源请求会被立刻置空：\n\n");
            for (String h : hosts) {
                msg.append("  • ").append(h).append('\n');
            }
            msg.append("\n换了网络环境（切换 Wi-Fi / 开关代理）后建议清空。");
        }
        new AlertDialog.Builder(this)
                .setTitle("不可达域名（" + hosts.length + "）")
                .setMessage(msg.toString())
                .setPositiveButton(hosts.length > 0 ? "清空名单" : "知道了",
                        hosts.length == 0 ? null : new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                if (MainActivity.this.cacheManager != null) {
                                    MainActivity.this.cacheManager.clearSlowHosts();
                                }
                                Toast.makeText(MainActivity.this, "已清空不可达域名名单",
                                        Toast.LENGTH_SHORT).show();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showFrameRateDialog() {
        final int current = this.prefs.getInt(PREF_FRAME_RATE, 0);
        final String customTag = "自定义…";
        final float screenHz = refreshRateHz();
        int screen = Math.round(screenHz);
        // 动态标签：超过屏幕刷新率的档位标注"屏幕仅 xxHz"，避免误以为设置无效
        String[] base = frameRateLabelsFor(screenHz);
        String[] labels = new String[base.length + 1];
        for (int i = 0; i < base.length; i++) {
            labels[i] = base[i] + (FRAME_RATE_OPTIONS[i] == current ? "  ✓当前" : "");
        }
        // 当前值若高于屏幕刷新率，额外提示一次：实际被系统钳到屏幕上限
        boolean overScreen = current > screen + 1;
        boolean customActive = isCustomFrameRate(current);
        labels[labels.length - 1] = customActive
                ? customTag + "（当前 " + current + " fps）" : customTag;

        // 修复：setMessage 太长会把 setItems 的列表区域挤没，只剩"取消"按钮。
        // 改用自定义 View：标题 + 说明 + 选项列表放在一个垂直 LinearLayout 里，
        // 选项用 ListView 承载，确保所有档位都可见可点。
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (20 * density);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, 0, pad, 0);

        TextView desc = new TextView(this);
        String descText = "降低帧率可减少每帧的 JS/布局/绘制开销，是最直接的省电手段。"
                + "20-30 fps 适合挂机，60 fps 以上适合阅读动画较多的场景。";
        if (overScreen) {
            descText += "\n\n注意：当前设置 " + current + " fps 高于本机屏幕 " + screen
                    + "Hz，实际会被系统钳制到 " + screen + " fps。";
        }
        desc.setText(descText);
        desc.setTextSize(14);
        desc.setLineSpacing(4 * density, 1.0f);
        root.addView(desc);

        final ListView listView = new ListView(this);
        listView.setAdapter(new ArrayAdapter<String>(this,
                android.R.layout.simple_list_item_1, labels));
        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int which, long id) {
                if (which == labels.length - 1) {
                    showFrameRateCustomDialog(current);
                    return;
                }
                applyFrameRateChoice(FRAME_RATE_OPTIONS[which]);
            }
        });
        // 限制 ListView 高度，避免撑爆对话框；8 个选项 × 48dp ≈ 384dp
        int maxListHeight = (int) (380 * density);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                Math.min(maxListHeight, (int) (380 * density)));
        listView.setLayoutParams(lp);
        root.addView(listView);

        new AlertDialog.Builder(this)
                .setTitle("渲染帧率上限")
                .setView(root)
                .setNegativeButton("取消", null)
                .show();
    }

    /** 当前值是否落在预设档位之外（即自定义）。 */
    private static boolean isCustomFrameRate(int fps) {
        if (fps <= 0) {
            return false;
        }
        for (int option : FRAME_RATE_OPTIONS) {
            if (option == fps) {
                return false;
            }
        }
        return true;
    }

    private void showFrameRateCustomDialog(int current) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (getResources().getDisplayMetrics().density * 20.0f);
        layout.setPadding(pad, pad / 2, pad, 0);

        final EditText input = new EditText(this);
        input.setHint(FRAME_RATE_MIN + " - " + FRAME_RATE_MAX);
        input.setSingleLine(true);
        input.setInputType(2); // TYPE_CLASS_NUMBER
        if (current > 0) {
            input.setText(String.valueOf(current));
        }
        layout.addView(input);

        new AlertDialog.Builder(this)
                .setTitle("自定义帧率上限")
                .setMessage("输入 " + FRAME_RATE_MIN + " - " + FRAME_RATE_MAX
                        + " 之间的数值（fps）。数值越低越省电。")
                .setView(layout)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        int fps;
                        try {
                            fps = Integer.parseInt(input.getText().toString().trim());
                        } catch (NumberFormatException e) {
                            fps = -1;
                        }
                        if (fps < FRAME_RATE_MIN || fps > FRAME_RATE_MAX) {
                            Toast.makeText(MainActivity.this,
                                    "请输入 " + FRAME_RATE_MIN + " - " + FRAME_RATE_MAX
                                            + " 之间的数值", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        applyFrameRateChoice(fps);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 保存并即时应用帧率上限（0 = 系统默认）。挂机模式下实际值会被再压一档。 */
    private void applyFrameRateChoice(int fps) {
        this.prefs.edit().putInt(PREF_FRAME_RATE, fps).apply();
        int effective = effectiveFrameRate();
        applyFrameRateLimit(effective);
        String extra = effective != fps ? "（挂机模式限制中）" : "";
        if (effective > 0 && !this.rafHookInstalled) {
            // 页面加载时没走注入，hook 还没装：改变量不会生效，需要重新加载一次
            extra += "；请点「重新加载页面」后生效";
        }
        Toast.makeText(this, "渲染帧率：" + frameRateLabel(effective) + extra,
                Toast.LENGTH_LONG).show();
    }

    private class TavernWebViewClient extends WebViewClient {
        /**
         * 站内导航留在 WebView，站外链接交给系统浏览器。
         *
         * <p>此前一律 return false：等同于任何页面（广告跳转、被投毒的扩展外链、
         * 聊天里点到的恶意地址）都能在这个挂着 JS 接口的 WebView 里执行脚本。
         * 现在只放行配置的服务器来源，其余一律外抛，非 http(s) 协议同样交给系统。</p>
         */
        @Override
        public boolean shouldOverrideUrlLoading(WebView webView, WebResourceRequest request) {
            // 只拦主框架导航：跨域 iframe（视频嵌入、扩展面板）必须留在 WebView 里，
            // 一律外抛会把这些功能直接废掉。
            if (request == null || !request.isForMainFrame()) {
                return false;
            }
            Uri uri = request.getUrl();
            if (uri == null || uri.getScheme() == null) {
                return false;
            }
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                // intent://、market://、weixin:// 这类只能交给系统：留在 WebView
                // 里既不会打开对应应用，也换不来任何可用的页面。
                return openExternally(uri);
            }
            String url = uri.toString();
            if (sameServerOrigin(url)) {
                return false;
            }
            // 同一站点的其他子域：云酒馆把账户中心/回调放在主域上，外抛会让
            // 登录态留在浏览器里。这里只放宽"在哪加载"，桥仍按严格同源开关。
            if (UrlKit.isSameSite(url, MainActivity.this.serverUrl)) {
                PerfLog.i(TAG, "same-site navigation stays inside: "
                        + TextKit.shortUrl(url));
                return false;
            }
            if (UrlKit.isLoginHost(url, MainActivity.this.loginHosts)) {
                PerfLog.i(TAG, "login navigation stays inside: "
                        + TextKit.shortUrl(url));
                return false;
            }
            if (!MainActivity.this.openExternal) {
                // 用户主动关掉了外抛：站外页面也在壳内开。桥不会跟着放行，
                // 这些页面拿不到 TavernKeep，和"外抛到浏览器"在权限上等价。
                PerfLog.i(TAG, "external navigation stays inside (setting off): "
                        + TextKit.shortUrl(url));
                return false;
            }
            return openExternally(uri);
        }

        /** 用系统浏览器/对应应用打开链接，返回 true 表示这次导航已被消费。 */
        private boolean openExternally(Uri uri) {
            // 成功外抛也要留痕：用户反馈"怎么跳出去了"时，没有这条日志就只能猜
            PerfLog.i(TAG, "open externally: " + TextKit.shortUrl(uri.toString()));
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, uri));
            } catch (Exception e) {
                PerfLog.w(TAG, "cannot open external url: " + TextKit.shortUrl(uri.toString()));
                Toast.makeText(MainActivity.this, "没有可以打开该链接的应用",
                        Toast.LENGTH_SHORT).show();
            }
            return true;
        }

        @Override
        public void onPageStarted(WebView webView, String str, Bitmap bitmap) {
            // 登录页一旦被允许在壳内加载，它就和酒馆共用同一个 WebView。原生接口是
            // WebView 级的，这里按文档来源开关：只有服务器自己的页面才拿得到 TavernKeep。
            MainActivity.this.setBridgeEnabled(webView,
                    UrlKit.isTrustedMainUrl(str, MainActivity.this.serverUrl));
            // 新的一次导航开始，上一次的失败提示先收起来；真失败会在 onReceivedError 里再亮。
            MainActivity.this.hideConnectionBar();
            MainActivity.this.authRetryCount = 0;
            MainActivity.this.authRetryWindowStart = 0L;
            MainActivity.this.bridgeSession.beginDocument(str, MainActivity.this.serverUrl);
            if (MainActivity.this.replyNotifier != null) {
                MainActivity.this.replyNotifier.resetDocument();
            }
            // 低版本没有文档开始注入：在导航刚开始时补一次，尽量抢在页面脚本之前
            if (Build.VERSION.SDK_INT < 33) {
                try {
                    webView.evaluateJavascript(MainActivity.this.frameRateJs(), null);
                } catch (Exception ignored) {
                }
            }
            MainActivity.this.pageStartMs = SystemClock.elapsedRealtime();
            MainActivity.this.pageUrl = str == null ? EMPTY : str;
            MainActivity.this.lastMainUrl = MainActivity.this.pageUrl;
            MainActivity.this.pageStarts++;
            // 60 秒窗口内统计加载次数：正常使用是 1，循环重载会持续增长
            long now = MainActivity.this.pageStartMs;
            if (MainActivity.this.reloadWindowStart == 0L
                    || now - MainActivity.this.reloadWindowStart > 60000L) {
                MainActivity.this.reloadWindowStart = now;
                MainActivity.this.reloadsInWindow = 1;
            } else {
                MainActivity.this.reloadsInWindow++;
                int n = MainActivity.this.reloadsInWindow;
                if (n == 3 || n == 5 || n % 10 == 0) {
                    PerfLog.w(TAG, "page reload storm: " + n + " loads in "
                            + ((now - MainActivity.this.reloadWindowStart) / 1000L)
                            + "s (process up "
                            + ((MainActivity.this.processStartMs > 0L
                                    ? now - MainActivity.this.processStartMs : 0L) / 1000L)
                            + "s), url=" + TextKit.shortUrl(str));
                }
            }
            PerfMonitor.setPageCounts(MainActivity.this.pageStarts, MainActivity.this.pageFinishes);
            PerfLog.d(TAG, "page start: " + TextKit.shortUrl(str));
            injectScripts(webView);
        }

        @Override
        public void onPageFinished(WebView webView, String str) {
            // 重定向后 onPageStarted 的地址可能已过期，用"页面实际停在哪"覆盖一次
            try {
                String actual = webView.getUrl();
                MainActivity.this.lastMainUrl = actual == null ? EMPTY : actual;
            } catch (Exception ignored) {
            }
            // 确认 hook 真的进了页面：读一次标志位，结果进性能报告
            try {
                webView.evaluateJavascript(
                        "(function(){try{return !!window.__tkRafHooked;}catch(e){return false;}})()",
                        new ValueCallback<String>() {
                            @Override
                            public void onReceiveValue(String value) {
                                boolean on = "true".equals(value);
                                MainActivity.this.rafHookInstalled = on;
                                PerfMonitor.setRafHook(on);
                            }
                        });
            } catch (Exception ignored) {
            }
            // 顺带判断站点用的是哪种登录：只影响菜单文案，不参与认证决策
            try {
                webView.evaluateJavascript(
                        "(function(){try{return !!(document.querySelector('input[type=password]')"
                                + "||document.querySelector('#login_button,#login_form')"
                                + "||/\\/login\\b/.test(location.pathname));}catch(e){return false;}})()",
                        new ValueCallback<String>() {
                            @Override
                            public void onReceiveValue(String value) {
                                boolean native_ = "true".equals(value);
                                MainActivity.this.loginModeNative = native_;
                                if (!MainActivity.this.loginModeProbed) {
                                    MainActivity.this.loginModeProbed = true;
                                    PerfLog.i(TAG, "login mode detected: "
                                            + (native_ ? "sillytavern-account" : "basic-or-none"));
                                }
                            }
                        });
            } catch (Exception ignored) {
            }
            long start = MainActivity.this.pageStartMs;
            long cost = start > 0L ? SystemClock.elapsedRealtime() - start : -1L;
            MainActivity.this.pageStartMs = 0L;
            MainActivity.this.pageFinishes++;
            long ps = MainActivity.this.processStartMs;
            long upMs = ps > 0L ? SystemClock.elapsedRealtime() - ps : -1L;
            if (!MainActivity.this.firstFinishLogged) {
                // 真正的冷启动：只有本进程第一次加载完成才算
                MainActivity.this.firstFinishLogged = true;
                PerfLog.i(TAG, "page finish: " + TextKit.shortUrl(str) + " in " + cost + "ms");
                if (upMs > 0L) {
                    PerfLog.i(TAG, "cold start: " + upMs
                            + "ms (process start -> first page finish)");
                }
            } else {
                // 之后的每次完成都是重载：报单次耗时 + 本次是第几次 + 进程已运行多久，
                // 不再打印单调上涨的"cold start"，那会让人误判成反复冷启动。
                PerfLog.i(TAG, "page finish #" + MainActivity.this.pageFinishes
                        + " in " + cost + "ms (reload, process up " + upMs + "ms)");
            }
            PerfMonitor.setPageCounts(MainActivity.this.pageStarts, MainActivity.this.pageFinishes);
            injectScripts(webView);
            maybeWarnUnsupportedPasskey(webView, str);
        }

        @Override
        public void onReceivedError(WebView webView, WebResourceRequest request,
                                    WebResourceError error) {
            boolean main = request != null && request.isForMainFrame();
            String desc = error == null ? "?" : (error.getErrorCode() + " " + error.getDescription());
            String url = request == null ? "?" : String.valueOf(request.getUrl());
            if (main) {
                PerfLog.w(TAG, "page error: " + desc + " url=" + TextKit.shortUrl(url));
                // ERR_ABORTED 是这次导航被新的导航取代（连点、重定向），浏览器会自己继续，
                // 不是真的连不上，弹提示只会误报。
                boolean aborted = error != null
                        && String.valueOf(error.getDescription()).contains("ERR_ABORTED");
                if (!aborted) {
                    MainActivity.this.showConnectionBar();
                }
            } else {
                PerfLog.d(TAG, "resource error: " + desc + " url=" + TextKit.shortUrl(url));
            }
        }

        @Override
        public void onReceivedHttpError(WebView webView, WebResourceRequest request,
                                        WebResourceResponse errorResponse) {
            int code = errorResponse == null ? -1 : errorResponse.getStatusCode();
            String url = request == null ? "?" : String.valueOf(request.getUrl());
            if (code >= 400) {
                PerfLog.d(TAG, "http " + code + " " + TextKit.shortUrl(url));
            }
        }

        @Override
        public void onReceivedHttpAuthRequest(WebView webView, HttpAuthHandler httpAuthHandler,
                                              String str, String str2) {
            String expectedHost = UrlKit.hostOf(MainActivity.this.serverUrl);
            String challengedHost = str == null ? EMPTY : str;
            if (expectedHost.startsWith("[") && expectedHost.endsWith("]")) {
                expectedHost = expectedHost.substring(1, expectedHost.length() - 1);
            }
            if (challengedHost.startsWith("[") && challengedHost.endsWith("]")) {
                challengedHost = challengedHost.substring(1, challengedHost.length() - 1);
            }
            String currentPage = webView == null ? null : webView.getUrl();
            if (expectedHost.isEmpty() || !expectedHost.equalsIgnoreCase(challengedHost)
                    || (currentPage != null && !currentPage.isEmpty()
                    && !"about:blank".equals(currentPage)
                    && !UrlKit.isTrustedMainUrl(currentPage, MainActivity.this.serverUrl))) {
                httpAuthHandler.cancel();
                PerfLog.w(TAG, "http auth rejected outside configured server");
                return;
            }
            String user = MainActivity.this.authUser;
            long now = SystemClock.elapsedRealtime();
            if (now - MainActivity.this.authRetryWindowStart > AUTH_RETRY_WINDOW_MS) {
                MainActivity.this.authRetryWindowStart = now;
                MainActivity.this.authRetryCount = 0;
            }
            if (!user.isEmpty() && MainActivity.this.authRetryCount < AUTH_RETRY_LIMIT) {
                MainActivity.this.authRetryCount++;
                // 只记 host/realm/次数，绝不记录凭据
                PerfLog.i(TAG, "http auth: retry with saved user for " + str + " realm=" + str2
                        + " (" + MainActivity.this.authRetryCount + "/" + AUTH_RETRY_LIMIT + ")");
                httpAuthHandler.proceed(user, MainActivity.this.authPass);
            } else {
                PerfLog.w(TAG, "http auth: failed for " + str + " realm=" + str2
                        + " (hasSaved=" + !user.isEmpty()
                        + ", attempts=" + MainActivity.this.authRetryCount + ")");
                httpAuthHandler.cancel();
                MainActivity.this.showAuthDialog(!user.isEmpty());
            }
        }

        /**
         * 旧实现在这里对每个请求 new Thread 抓全量内容再整包读进内存，等于把 WebKit
         * 网络栈的活重做一遍（双倍流量/解码/内存），且线程数不可控。
         * 现在：命中磁盘缓存直接流式返回；未命中只提交一次有界线程池的后台预取，
         * 当前请求交给 WebKit 自己加载，方法立刻返回。
         */
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView webView,
                                                          WebResourceRequest request) {
            if (request != null && request.getUrl() != null
                    && UrlKit.isBlockedPublicHttp(request.getUrl().toString(),
                            MainActivity.this.trustedHttpOrigins)) {
                PerfMonitor.count("net.cleartext.blocked");
                return new WebResourceResponse("text/plain", "UTF-8", 403, "HTTPS Required",
                        java.util.Collections.<String, String>emptyMap(),
                        new ByteArrayInputStream(SERVER_URL_HELP.getBytes(StandardCharsets.UTF_8)));
            }
            CacheManager cm = MainActivity.this.cacheManager;
            if (cm == null) {
                return null;
            }
            // 热路径组合入口：一次 URL 解析 + 一次 MD5 + 一次 stat，
            // 同时完成命中判断与预取触发（替代旧 getCached + prefetch 两条路径，
            // 后者要重复解析 4~5 次 URL、算 3 次 MD5）。方法本身在 WebView 网络线程上
            // 执行，每个子资源都会走到，首屏累计可达上百次。
            long t0 = System.nanoTime();
            // 帧率限制生效时：主文档自己取回、在 <head> 后插入 rAF hook 再交还。
            // 这是唯一能保证 hook 早于页面脚本执行的办法（原生 WebView 无 document-start 注入）。
            if (!injectDisabled
                    && isInjectableDocumentRequest(request)
                    && frameIntervalMs(effectiveFrameRate()) > 0
                    && sameServerOrigin(request.getUrl().toString())) {
                WebResourceResponse injected =
                        fetchInjectedDocument(request.getUrl().toString());
                if (injected != null) {
                    injectFailStreak = 0;
                    PerfMonitor.mark("intercept.total", System.nanoTime() - t0);
                    return injected;
                }
                if (++injectFailStreak >= INJECT_FAIL_LIMIT) {
                    injectDisabled = true;
                    PerfLog.w(TAG, "inject disabled for this session after "
                            + injectFailStreak + " failures");
                    PerfMonitor.count("html.inject.disabled");
                }
            }
            // 空 src 的 <img> 会被浏览器解析成当前页面地址（首页 HTML），
            // SillyTavern 的头像/表情/裁剪弹窗都这么写，实测每 2 秒白下一遍 734KB。
            // 用 Accept 头识别「要的是图片」，连同 URL 一起交给 CacheManager 拦截。
            Map<String, String> hdrs = request.getRequestHeaders();
            String accept = hdrs == null ? null : hdrs.get("Accept");
            boolean wantsImage = accept != null && accept.startsWith("image/");
            WebResourceResponse resp = cm.intercept(request.getUrl().toString(),
                    MainActivity.this.userAgent,
                    MainActivity.this.authUser, MainActivity.this.authPass,
                    "GET".equalsIgnoreCase(request.getMethod()), wantsImage);
            PerfMonitor.mark("intercept.total", System.nanoTime() - t0);
            return resp;
        }

        /**
         * 渲染进程被系统回收（低内存）或崩溃。按官方规范：
         * 返回 false 应用会被系统杀掉；死掉的渲染进程对应的 WebView 实例不能复用，
         * 必须销毁后新建。这里前台当场重建（用户几乎无感），后台则置位等 onStart 再建。
         */
        @Override
        public boolean onRenderProcessGone(WebView webView, RenderProcessGoneDetail detail) {
            MainActivity.this.bridgeSession.clear();
            boolean crashed = detail != null && detail.didCrash();
            Log.w(TAG, "render process gone, didCrash=" + crashed);
            PerfLog.w(TAG, "render process gone, didCrash=" + crashed
                    + ", foreground=" + MainActivity.this.activityResumed);
            if (MainActivity.this.webView == webView) {
                MainActivity.this.webView = null;
            }
            try {
                webView.setDownloadListener(null);
            } catch (Exception ignored) {
            }
            try {
                webView.removeJavascriptInterface("TavernKeep");
            } catch (Exception ignored) {
            }
            ViewGroup parent = (ViewGroup) webView.getParent();
            if (parent != null) {
                parent.removeView(webView);
            }
            try {
                webView.destroy();
            } catch (Exception ignored) {
            }
            if (MainActivity.this.activityResumed) {
                MainActivity.this.createWebView();
            } else {
                MainActivity.this.pendingWebViewRecovery = true;
            }
            return true;
        }
    }

    private String getServerUrl() {
        String url = this.serverUrl;
        if (url.isEmpty()) {
            return DEFAULT_SERVER_URL;
        }
        return url.endsWith("/") ? url : url + "/";
    }

    private String getAuthUser() {
        return this.authUser;
    }

    private String getAuthPass() {
        return this.authPass;
    }

    private void showAuthDialog(boolean wrongCredential) {
        if (isFinishing() || isDestroyed() || this.authDialogShowing) {
            return;
        }
        this.authDialogShowing = true;
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (getResources().getDisplayMetrics().density * 20.0f);
        layout.setPadding(pad, pad / 2, pad, 0);

        final EditText userInput = new EditText(this);
        userInput.setHint("用户名");
        userInput.setSingleLine(true);
        userInput.setText(this.authUser);
        layout.addView(userInput);

        final EditText passInput = new EditText(this);
        passInput.setHint("密码");
        passInput.setSingleLine(true);
        passInput.setInputType(129);
        passInput.setText(this.authPass);
        layout.addView(passInput);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(wrongCredential ? "账号或密码错误，请重新输入" : "登录 SillyTavern")
                .setMessage("请输入服务器 basicAuth 的账号和密码")
                .setView(layout)
                .setCancelable(false)
                .setPositiveButton("登录", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialogInterface, int i) {
                        String user = userInput.getText().toString().trim();
                        MainActivity.this.prefs.edit()
                                .putString(PREF_USER, user)
                                .putString(PREF_PASS, passInput.getText().toString())
                                .apply();
                        MainActivity.this.reloadPrefs();
                        MainActivity.this.authRetryCount = 0;
            MainActivity.this.authRetryWindowStart = 0L;
                        // WebView 内部会缓存 HTTP 认证凭据，而清除它的公开 API
                        // （WebViewDatabase.clearHttpAuthUsernamePassword）在 API 35 已移除。
                        // 这里用空值覆盖该 host 的缓存；preSeedHttpAuth 随后会写入新凭据。
                        try {
                            WebView wv0 = MainActivity.this.webView;
                            String h0 = CacheManager.hostOf(MainActivity.this.serverUrl);
                            if (wv0 != null && !h0.isEmpty()) {
                                wv0.setHttpAuthUsernamePassword(h0, null, "", "");
                            }
                        } catch (Exception unused) {
                        }
                        WebView wv = MainActivity.this.webView;
                        if (wv != null) {
                            String url = MainActivity.this.getServerUrl();
                            if (!url.isEmpty()) {
                                loadServerPage(wv, url);
                            } else {
                                wv.reload();
                            }
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialogInterface) {
                MainActivity.this.authDialogShowing = false;
            }
        });
        dialog.show();
    }

    /**
     * 首次启动引导：一页填完服务器地址与可选凭据。
     *
     * <p>原来是一串裸对话框（先问地址、失败再问账号密码），新用户第一眼看到
     * 一个空输入框，不知道这是什么应用、也不知道要填什么。这里把"这是什么东西、
     * 你需要准备什么、哪些可以不填"一次讲完，减少第一屏的困惑。</p>
     */
    private void showOnboardingDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (20 * density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad / 2, pad, 0);

        TextView intro = new TextView(this);
        intro.setText("这是 Tavernium —— SillyTavern 的 Android 客户端。\n\n"
                + "它本身不含任何内容，只是把你已经搭好的 SillyTavern "
                + "在手机上跑得更顺：缓存加速、弱网跳过不可达域名、帧率控制、挂机黑屏。\n\n"
                + "所以第一步，需要一个能访问的服务器地址。");
        intro.setTextSize(13);
        intro.setLineSpacing(3 * density, 1.0f);
        root.addView(intro);

        // 首启就能离线看指引；用独立对话框叠加，关掉后仍回到这份表单，不丢输入
        TextView guideLink = new TextView(this);
        guideLink.setText("第一次用？查看使用指引 ›");
        guideLink.setTextSize(13);
        guideLink.setTextColor(0xFFF0B45C);
        guideLink.setPadding(0, (int) (8 * density), 0, 0);
        guideLink.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showGuideDialog();
            }
        });
        root.addView(guideLink);

        TextView labelServer = new TextView(this);
        labelServer.setText("服务器地址（必填）");
        labelServer.setTextSize(13);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = (int) (12 * density);
        labelServer.setLayoutParams(lp);
        root.addView(labelServer);

        final EditText inputServer = new EditText(this);
        inputServer.setHint("https://your-server.com/");
        inputServer.setText(this.serverUrl);
        inputServer.setSingleLine(true);
        root.addView(inputServer);

        TextView labelUser = new TextView(this);
        labelUser.setText("用户名（可选）");
        labelUser.setTextSize(13);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = (int) (10 * density);
        labelUser.setLayoutParams(lp2);
        root.addView(labelUser);

        final EditText inputUser = new EditText(this);
        inputUser.setHint("打开网址时浏览器先弹系统认证框，才需要填");
        inputUser.setText(this.authUser);
        inputUser.setSingleLine(true);
        root.addView(inputUser);

        TextView labelPass = new TextView(this);
        labelPass.setText("密码（可选）");
        labelPass.setTextSize(13);
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp3.topMargin = (int) (10 * density);
        labelPass.setLayoutParams(lp3);
        root.addView(labelPass);

        final EditText inputPass = new EditText(this);
        inputPass.setHint("与上面的用户名配对");
        inputPass.setText(this.authPass);
        inputPass.setSingleLine(true);
        inputPass.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        root.addView(inputPass);

        TextView note = new TextView(this);
        note.setText("账号密码会保存在本机，只用于访问你自己的服务器。\n\n"
                + "如果进页面后看到的是 SillyTavern 自己的登录界面，上面两栏留空即可——"
                + "直接在里面登录，App 会自动记住。\n\n"
                + SERVER_URL_HELP + "\n\n"
                + "填错或以后要改，可在「网络与账号」里重新输入账号密码或退出登录。");
        note.setTextSize(12);
        note.setLineSpacing(2 * density, 1.0f);
        LinearLayout.LayoutParams lp4 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp4.topMargin = (int) (12 * density);
        note.setLayoutParams(lp4);
        root.addView(note);

        new AlertDialog.Builder(this)
                .setTitle("开始使用")
                .setView(root)
                .setCancelable(false)
                .setPositiveButton("开始使用", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String url = inputServer.getText().toString().trim();
                        if (!url.startsWith("http://") && !url.startsWith("https://")) {
                            Toast.makeText(MainActivity.this,
                                    "地址要以 http:// 或 https:// 开头",
                                    Toast.LENGTH_LONG).show();
                            showOnboardingDialog();
                            return;
                        }
                        final String candidate = url;
                        if (!isAllowedServerAddress(candidate)) {
                            confirmTrustHttp(candidate, new Runnable() {
                                @Override
                                public void run() {
                                    commitOnboardingServer(candidate,
                                            inputUser.getText().toString().trim(),
                                            inputPass.getText().toString());
                                }
                            }, new Runnable() {
                                @Override
                                public void run() {
                                    showOnboardingDialog();
                                }
                            });
                            return;
                        }
                        commitOnboardingServer(candidate,
                                inputUser.getText().toString().trim(),
                                inputPass.getText().toString());
                    }
                })
                .show();
    }

    /** 首次引导的落盘：写偏好、加载页面、提示电池优化。 */
    private void commitOnboardingServer(String url, String user, String pass) {
        String normalized = url.endsWith("/") ? url : url + "/";
        this.prefs.edit()
                .putString(PREF_SERVER_URL, normalized)
                .putString(PREF_USER, user)
                .putString(PREF_PASS, pass)
                .apply();
        reloadPrefs();
        WebView wv = this.webView;
        if (wv != null) {
            loadServerPage(wv, normalized);
        }
        // 配置完成后再提白名单：首次安装时打断引导没有意义
        maybePromptBatteryOptimization();
    }

    /**
     * 明文 http 且不在私有网段时，交给用户显式确认。
     *
     * <p>默认策略不放开：明文链路上的任何一跳都能改页面内容、读聊天记录。
     * 但 Tailscale、ZeroTier、自建反代这些场景确实只能用 http，所以留一次确认机会；
     * 记住的是精确 origin（scheme + host + port），不是整段网络。</p>
     */
    private void confirmTrustHttp(final String url, final Runnable onProceed, final Runnable onCancel) {
        final String origin = UrlKit.originOf(url);
        if (origin.isEmpty()) {
            Toast.makeText(this, SERVER_URL_HELP, Toast.LENGTH_LONG).show();
            onCancel.run();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("使用明文连接？")
                .setMessage("这个地址不在局域网或组网工具的私有网段内，连接内容可能被同一网络中的"
                        + "其他人读取或篡改。\n\n" + origin + "\n\n"
                        + "如果这是你自己用 Tailscale、ZeroTier 或反向代理搭的私有链路，可以继续。")
                .setPositiveButton("仍然使用", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        rememberTrustedOrigin(url);
                        onProceed.run();
                    }
                })
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        onCancel.run();
                    }
                })
                .show();
    }

    private void showServerDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (getResources().getDisplayMetrics().density * 20.0f);
        layout.setPadding(pad, pad / 2, pad, 0);

        final EditText input = new EditText(this);
        input.setHint("https://your-sillytavern-server.com/");
        input.setText(this.serverUrl);
        input.setSingleLine(true);
        layout.addView(input);

        new AlertDialog.Builder(this)
                .setTitle("设置 SillyTavern 服务器地址")
                .setMessage("输入你的 SillyTavern 网址，保存后自动加载。以后地址变了，从菜单回到这里随时能改，不需要清除应用数据。\n\n" + SERVER_URL_HELP)
                .setView(layout)
                .setCancelable(false)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialogInterface, int i) {
                        String url = input.getText().toString().trim();
                        if (!url.startsWith("http://") && !url.startsWith("https://")) {
                            Toast.makeText(MainActivity.this, "地址必须以 http:// 或 https:// 开头",
                                    Toast.LENGTH_SHORT).show();
                            showServerDialog();
                            return;
                        }
                        final String candidate = url;
                        if (!isAllowedServerAddress(candidate)) {
                            confirmTrustHttp(candidate, new Runnable() {
                                @Override
                                public void run() {
                                    commitServerUrl(candidate);
                                }
                            }, new Runnable() {
                                @Override
                                public void run() {
                                    showServerDialog();
                                }
                            });
                            return;
                        }
                        commitServerUrl(candidate);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 设置页保存服务器地址：补结尾斜杠、落盘、重新加载。 */
    private void commitServerUrl(String url) {
        String normalized = url.endsWith("/") ? url : url + "/";
        this.prefs.edit().putString(PREF_SERVER_URL, normalized).apply();
        reloadPrefs();
        WebView wv = this.webView;
        if (wv != null) {
            loadServerPage(wv, normalized);
        }
    }

    /**
     * 退出登录：清 Cookie + 清 Basic 凭据 + 重载。
     *
     * <p>两种认证的"登出"动作不同——原生账号清 Cookie，Basic Auth 清凭据。
     * 用户不该被迫先判断自己是哪种，所以一个动作把两样都清掉，覆盖所有情况。</p>
     */
    private void doLogout() {
        try {
            android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
            cm.removeAllCookies(null);
            cm.flush();
        } catch (Exception e) {
            PerfLog.w(TAG, "clear cookies failed: " + e);
        }
        this.prefs.edit().remove(PREF_USER).remove(PREF_PASS).apply();
        this.authUser = "";
        this.authPass = "";
        WebView wv = this.webView;
        if (wv != null) {
            // 同 showAuthDialog：清除 HTTP 认证缓存的 API 已被移除，改为置空覆盖。
            // 若该 WebView 版本忽略空值，最坏结果是仍带旧凭据——用户可用
            // 「重新输入账号密码」直接覆盖，不会卡死。
            try {
                String host = CacheManager.hostOf(this.serverUrl);
                if (!host.isEmpty()) {
                    wv.setHttpAuthUsernamePassword(host, null, "", "");
                }
            } catch (Exception ignored) {
            }
            String url = this.serverUrl;
            if (url != null && !url.isEmpty()) {
                loadServerPage(wv, url);
            }
        }
        this.loginModeNative = false;
        this.loginModeProbed = false;
        PerfLog.i(TAG, "logout: cookies + basic credentials cleared");
    }

    private void confirmLogout() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("退出登录")
                .setMessage("会清除网页 Cookie 与本机保存的账号密码，然后重新加载页面。"
                        + "\n\n下次进入需要重新登录。")
                .setPositiveButton("退出", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        doLogout();
                        Toast.makeText(MainActivity.this, "已退出登录", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showMenuDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        boolean keepOn = this.prefs.getBoolean(PREF_KEEP_SCREEN_ON, true);
        boolean pauseBg = this.prefs.getBoolean(PREF_PAUSE_IN_BACKGROUND, false);
        // 主菜单只放"打开就想点"的入口。服务器、账号、显示、更新这些要翻来改去的
        // 项按域分成三个子页，一次列出十几项反而找不到东西。
        String[] items = new String[]{
                "返回上一级",
                keepOn ? "屏幕常亮：开（点击关闭省电）" : "屏幕常亮：关（点击开启）",
                pauseBg ? "后台暂停网页：开（点击切回恢复）" : "后台暂停网页：关（点击开启省电）",
                "挂机模式：" + idleModeLabel() + "（点击切换）",
                "重新加载页面",
                "网络与账号设置…",
                "显示设置…",
                "更新、调试与其他设置…",
                "使用指引"
        };
        new AlertDialog.Builder(this)
                .setTitle("Tavernium")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialogInterface, int i) {
                        onMainMenuSelected(i);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void onMainMenuSelected(int i) {
        WebView wv;
        switch (i) {
            case 0:
                wv = this.webView;
                if (wv != null && wv.canGoBack()) {
                    wv.goBack();
                } else {
                    Toast.makeText(this, "没有上一页了", Toast.LENGTH_SHORT).show();
                }
                return;
            case 1:
                boolean nowKeep = !this.prefs.getBoolean(PREF_KEEP_SCREEN_ON, true);
                this.prefs.edit().putBoolean(PREF_KEEP_SCREEN_ON, nowKeep).apply();
                applyKeepScreenOn(nowKeep);
                Toast.makeText(this, nowKeep ? "屏幕常亮已开启" : "屏幕常亮已关闭，省电模式",
                        Toast.LENGTH_SHORT).show();
                return;
            case 2:
                boolean nowPause = !this.prefs.getBoolean(PREF_PAUSE_IN_BACKGROUND, false);
                this.prefs.edit().putBoolean(PREF_PAUSE_IN_BACKGROUND, nowPause).apply();
                Toast.makeText(this, nowPause ? "后台将暂停网页定时器（最省电，但后台生成会暂停）"
                        : "后台保持网页运行（不影响后台生成）", Toast.LENGTH_SHORT).show();
                return;
            case 3:
                showIdleModeDialog();
                return;
            case 4:
                wv = this.webView;
                if (wv != null) {
                    wv.reload();
                }
                return;
            case 5:
                showNetworkAccountMenu();
                return;
            case 6:
                showDisplayMenu();
                return;
            case 7:
                showUpdateDebugMenu();
                return;
            case 8:
                showGuideDialog();
                return;
            default:
        }
    }

    /** 更新渠道、通知、缓存与诊断；改名后不再兜住网络和显示的开关。 */
    private void showUpdateDebugMenu() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        String[] items = new String[]{
                "更新渠道：" + UpdateManager.channelLabel(
                        UpdateManager.channelOf(this.prefs)) + "（点击切换）",
                "检查更新（当前 " + BuildConfig.VERSION_NAME + "）",
                "回复完成通知：" + replyNotificationLabel(),
                "清空网页缓存",
                "调试与诊断…"
        };
        new AlertDialog.Builder(this)
                .setTitle("更新、调试与其他设置")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialogInterface, int i) {
                        onUpdateDebugSelected(i);
                    }
                })
                .setNegativeButton("返回", null)
                .show();
    }

    private void onUpdateDebugSelected(int i) {
        switch (i) {
            case 0:
                showUpdateChannelDialog();
                return;
            case 1:
                checkUpdates();
                return;
            case 2:
                showReplyNotificationDialog();
                return;
            case 3:
                clearWebCache();
                return;
            case 4:
                showDebugMenu();
                return;
            default:
        }
    }

    /** 服务器、登录与网络：连不上、登不上时才进来，顺手把改地址也收在这里。 */
    private void showNetworkAccountMenu() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        String[] items = new String[]{
                "修改服务器地址",
                "重新输入账号密码",
                "退出登录" + (this.loginModeNative
                        ? "（SillyTavern 账号）" : "（Basic Auth / 无密码）"),
                this.openExternal
                        ? "站外链接：用浏览器打开（点击改为应用内）"
                        : "站外链接：应用内打开（点击改为用浏览器）",
                "登录域名：" + this.loginHosts.size() + " 个（点击管理）",
                "已信任的明文地址：" + this.trustedHttpOrigins.size() + " 个（点击管理）",
                "jsDelivr 加速：" + jsdAccelLabel() + "（点击设置）"
        };
        new AlertDialog.Builder(this)
                .setTitle("网络与账号设置")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialogInterface, int i) {
                        onNetworkAccountSelected(i);
                    }
                })
                .setNegativeButton("返回", null)
                .show();
    }

    private void onNetworkAccountSelected(int i) {
        switch (i) {
            case 0:
                showServerDialog();
                return;
            case 1:
                showAuthDialog(false);
                return;
            case 2:
                confirmLogout();
                return;
            case 3:
                toggleOpenExternal();
                return;
            case 4:
                showLoginHostDialog();
                return;
            case 5:
                showTrustedHttpDialog();
                return;
            case 6:
                showJsdAccelDialog();
                return;
            default:
        }
    }

    /**
     * 站外链接是外抛还是就地打开。
     *
     * <p>关掉外抛不会放宽任何权限：站外页面的文档来源不是服务器，原生桥照样不开，
     * 只是省去了一次"跳浏览器再切回来"。</p>
     */
    private void toggleOpenExternal() {
        boolean now = !this.openExternal;
        this.openExternal = now;
        this.prefs.edit().putBoolean(PREF_OPEN_EXTERNAL, now).apply();
        PerfLog.i(TAG, "open external toggled: " + now);
        Toast.makeText(this, now
                        ? "站外链接将交给系统浏览器"
                        : "站外链接改为应用内打开（自定义 scheme 仍交给系统）",
                Toast.LENGTH_LONG).show();
    }

    /** 显示相关：帧率、挖孔、状态栏，都是改完立刻能看见的。 */
    private void showDisplayMenu() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        int frameRate = this.prefs.getInt(PREF_FRAME_RATE, 0);
        int idleMode = idleMode();
        String[] items = new String[]{
                idleMode != IDLE_OFF
                        ? "渲染帧率：" + frameRateLabel(frameRate) + "（挂机中，实际 "
                        + frameRateLabel(effectiveFrameRate()) + "）"
                        : "渲染帧率：" + frameRateLabel(frameRate) + "（点击修改）",
                "挖孔屏适配：" + cutoutModeLabel() + "（点击修改）",
                "状态栏：" + (this.prefs.getBoolean(PREF_SHOW_STATUS_BAR, false)
                        ? "常显（点击隐藏）" : "隐藏（点击常显）")
        };
        new AlertDialog.Builder(this)
                .setTitle("显示设置")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialogInterface, int i) {
                        onDisplayMenuSelected(i);
                    }
                })
                .setNegativeButton("返回", null)
                .show();
    }

    private void onDisplayMenuSelected(int i) {
        switch (i) {
            case 0:
                showFrameRateDialog();
                return;
            case 1:
                showCutoutDialog();
                return;
            case 2:
                toggleStatusBar();
                return;
            default:
        }
    }

    /** 清 WebView 缓存与历史；磁盘缓存由 CacheManager 一并作废。 */
    private void clearWebCache() {
        if (this.cacheManager != null) {
            this.cacheManager.clearCache();
        }
        WebView wv = this.webView;
        if (wv != null) {
            wv.clearCache(true);
            wv.clearHistory();
        }
        Toast.makeText(this, "缓存已清空", Toast.LENGTH_SHORT).show();
    }

    /** 挖孔屏适配当前档位的显示名。 */
    private String cutoutModeLabel() {
        switch (this.prefs.getInt(PREF_CUTOUT_MODE, CUTOUT_ADAPTIVE)) {
            case CUTOUT_ALWAYS:
                return "强制铺满";
            case CUTOUT_NEVER:
                return "避开挖孔";
            default:
                return "自适应";
        }
    }

    /** 三档挖孔适配；切换后立即改窗口属性，多数机型无需重启。 */
    private void showCutoutDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        final int[] values = {CUTOUT_ADAPTIVE, CUTOUT_ALWAYS, CUTOUT_NEVER};
        String[] items = new String[]{
                "自适应（推荐）：竖屏内容延伸到上下边缘，挖孔两侧也能显示",
                "强制铺满：横屏也铺满，侧边挖孔可能挡住内容",
                "避开挖孔：顶部整条留空，与旧版本行为一致"
        };
        // 说明放在标题里：setMessage 和 setItems 同时使用会把列表压成 0 高（部分 ROM）。
        new AlertDialog.Builder(this)
                .setTitle("挖孔屏适配（当前：" + cutoutModeLabel() + "）")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        MainActivity.this.prefs.edit()
                                .putInt(PREF_CUTOUT_MODE, values[which]).apply();
                        applyCutoutMode();
                        Toast.makeText(MainActivity.this, "已切换为「" + cutoutModeLabel()
                                + "」，如界面未变化请重新打开 App", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 管理用户显式信任的明文 http origin。 */
    private void showTrustedHttpDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        final String[] origins = this.trustedHttpOrigins.toArray(new String[0]);
        if (origins.length == 0) {
            Toast.makeText(this, "没有已信任的明文地址", Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.Arrays.sort(origins);
        // 标题承载说明：setMessage + setItems 在部分 ROM 上会把列表挤没。
        new AlertDialog.Builder(this)
                .setTitle("已信任的明文地址（" + origins.length + " 个，点击移除）")
                .setItems(origins, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        confirmForgetOrigin(origins[which]);
                    }
                })
                .setNeutralButton("全部清除", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        clearTrustedOrigins();
                        Toast.makeText(MainActivity.this, "已清除全部信任", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("返回", null)
                .show();
    }

    private void confirmForgetOrigin(final String origin) {
        new AlertDialog.Builder(this)
                .setTitle("移除信任")
                .setMessage(origin + "\n\n移除后这个地址将不再允许明文 http 连接。")
                .setPositiveButton("移除", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        forgetTrustedOrigin(origin);
                        Toast.makeText(MainActivity.this, "已移除", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 第三方登录域名管理。
     *
     * <p>这里只列用户自己加的项：内置那批随版本更新，用户删不掉也不需要管理。</p>
     */
    private void showLoginHostDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        final String[] custom = customLoginHosts().toArray(new String[0]);
        java.util.Arrays.sort(custom);
        if (custom.length == 0) {
            showLoginHostIntro();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("登录域名（点击移除）")
                .setItems(custom, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        confirmRemoveLoginHost(custom[which]);
                    }
                })
                .setPositiveButton("添加", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        showAddLoginHostDialog();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 还没有自定义项时的说明页：只讲内置了什么、为什么自建 SSO 要手动加。 */
    private void showLoginHostIntro() {
        new AlertDialog.Builder(this)
                .setTitle("第三方登录域名")
                .setMessage("内置 " + DEFAULT_LOGIN_HOSTS.length + " 个常见登录域名，跳转时留在应用内：\n"
                        + TextUtils.join("、", DEFAULT_LOGIN_HOSTS) + "\n\n"
                        + "自建的单点登录（Authentik、Keycloak、Authelia 等）要把它自己的域名加进来，"
                        + "否则登录页会被交给系统浏览器，授权完成后应用里仍是未登录。")
                .setPositiveButton("添加", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        showAddLoginHostDialog();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void showAddLoginHostDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint("auth.example.com");
        input.setInputType(android.text.InputType.TYPE_TEXT_VARIATION_URI);
        int pad = (int) (getResources().getDisplayMetrics().density * 16.0f);
        input.setPadding(pad, pad / 2, pad, pad / 2);
        new AlertDialog.Builder(this)
                .setTitle("添加登录域名")
                .setMessage("填域名就行，粘贴整条登录地址也能识别。\n"
                        + "添加后，跳转到该域名的登录页会留在应用内完成，授权完直接回到酒馆。")
                .setView(input)
                .setPositiveButton("添加", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String raw = input.getText() == null ? EMPTY : input.getText().toString();
                        int result = addLoginHost(raw);
                        if (result == 1) {
                            Toast.makeText(MainActivity.this, "已添加，下次登录生效",
                                    Toast.LENGTH_SHORT).show();
                        } else if (result == 2) {
                            Toast.makeText(MainActivity.this, "这个域名已经在列表里",
                                    Toast.LENGTH_SHORT).show();
                        } else {
                            Toast.makeText(MainActivity.this,
                                    "域名格式不对，只需主机名，例如 auth.example.com",
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 返回 1 添加成功 / 2 已存在 / 0 格式不可用。 */
    private int addLoginHost(String raw) {
        String host = UrlKit.normalizeLoginHost(raw);
        if (host.isEmpty()) {
            return 0;
        }
        if (this.loginHosts.contains(host)) {
            return 2;
        }
        Set<String> next = customLoginHosts();
        if (!next.add(host)) {
            return 2;
        }
        if (this.prefs != null) {
            this.prefs.edit().putStringSet(PREF_LOGIN_HOSTS, next).apply();
        }
        reloadLoginHosts();
        return 1;
    }

    private void confirmRemoveLoginHost(final String host) {
        new AlertDialog.Builder(this)
                .setTitle("移除登录域名")
                .setMessage(host + "\n\n移除后，登录跳到这个域名时会重新交给系统浏览器。")
                .setPositiveButton("移除", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        Set<String> next = customLoginHosts();
                        if (next.remove(host)) {
                            if (MainActivity.this.prefs != null) {
                                MainActivity.this.prefs.edit()
                                        .putStringSet(PREF_LOGIN_HOSTS, next).apply();
                            }
                            reloadLoginHosts();
                        }
                        Toast.makeText(MainActivity.this, "已移除", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private String replyNotificationLabel() {
        if (!this.prefs.getBoolean(PREF_REPLY_NOTIFICATIONS, false)) {
            return "关";
        }
        return this.replyNotifier != null && this.replyNotifier.permitted() ? "开" : "系统未允许";
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleReplyIntent(intent);
    }

    private void handleReplyIntent(Intent intent) {
        if (intent != null && ReplyNotifier.ACTION_OPEN_REPLY.equals(intent.getAction())) {
            setIdleMode(IDLE_OFF);
            if (this.replyNotifier != null) this.replyNotifier.clear();
        }
    }

    private void showReplyNotificationDialog() {
        final boolean enabled = this.prefs.getBoolean(PREF_REPLY_NOTIFICATIONS, false);
        new AlertDialog.Builder(this)
                .setTitle("回复完成通知")
                .setMessage("在后台、锁屏或防烧屏挂机时，收到角色回复后提醒您。\n\n"
                        + "通知只显示回复完成提示，不显示角色名和聊天内容。\n\n"
                        + "如果开启了「后台暂停网页」，生成和提醒也可能延后。"
                        + "通知需要酒馆页面仍在运行，并允许系统通知权限。")
                .setPositiveButton(enabled ? "关闭" : "开启", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        boolean turnOn = !enabled;
                        prefs.edit().putBoolean(PREF_REPLY_NOTIFICATIONS, turnOn).apply();
                        if (!turnOn) {
                            replyNotifier.clear();
                        } else {
                            injectScripts(webView);
                            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(ReplyNotifier.PERMISSION)
                                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                requestPermissions(new String[]{ReplyNotifier.PERMISSION}, REPLY_PERMISSION_REQUEST);
                            } else if (!replyNotifier.permitted()) {
                                Toast.makeText(MainActivity.this, "请在系统设置中允许回复通知", Toast.LENGTH_LONG).show();
                            }
                        }
                    }
                })
                .setNeutralButton("系统通知设置", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        try {
                            startActivity(new Intent("android.settings.APP_NOTIFICATION_SETTINGS")
                                    .putExtra("android.provider.extra.APP_PACKAGE", getPackageName()));
                        } catch (RuntimeException e) {
                            Toast.makeText(MainActivity.this, "请在系统设置中管理 Tavernium 通知", Toast.LENGTH_LONG).show();
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REPLY_PERMISSION_REQUEST) {
            boolean granted = results.length > 0
                    && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            Toast.makeText(this, granted ? "回复通知已开启"
                    : "系统未允许通知，您可以稍后在系统设置中开启", Toast.LENGTH_LONG).show();
        }
    }

    // ---------------- jsDelivr 加速 ----------------

    private String jsdAccelLabel() {
        if (this.prefs == null || !this.prefs.getBoolean(PREF_JSD_ACCEL, false)) {
            return "关";
        }
        return jsdActiveLine;
    }

    /** 首次启用要给风险确认；已启用则提供"重新探测/关闭"。 */
    private void showJsdAccelDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        boolean enabled = this.prefs.getBoolean(PREF_JSD_ACCEL, false);
        if (!enabled) {
            new AlertDialog.Builder(this)
                    .setTitle("启用 jsDelivr 加速？")
                    .setMessage("启用后，第三方扩展从 cdn.jsdelivr.net 拉取的 JS/CSS/字体等静态资源，"
                            + "会优先改从公益镜像 jsd.onmicrosoft.cn 获取。\n\n"
                            + "可能的风险：\n"
                            + "• 该镜像由第三方维护，可能随时关停、变慢或返回错误内容；\n"
                            + "• 无法保证每个文件与官方完全一致，理论上存在被篡改的风险；\n"
                            + "• 镜像方可以看到你请求了哪些前端资源（聊天内容不经过它）。\n\n"
                            + "已做的缓解：\n"
                            + "• 只对静态资源生效，API 与聊天数据不走镜像；\n"
                            + "• 镜像失败或变慢时自动回退官方；\n"
                            + "• 缓存仍按原始地址索引，切换线路不会污染缓存。\n\n"
                            + "以上风险由你自行承担。是否启用？")
                    .setPositiveButton("同意并启用", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            MainActivity.this.prefs.edit()
                                    .putBoolean(PREF_JSD_ACCEL, true).apply();
                            MainActivity.this.jsdActiveLine = "探测中";
                            probeJsdAccel();
                            Toast.makeText(MainActivity.this, "正在探测线路…", Toast.LENGTH_SHORT).show();
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        String detail = "官方 cdn.jsdelivr.net：" + (jsdOfficialMs > 0 ? jsdOfficialMs + " ms" : "未测通")
                + "\n镜像 jsd.onmicrosoft.cn：" + (jsdMirrorMs > 0 ? jsdMirrorMs + " ms" : "未测通")
                + "\n当前线路：" + jsdActiveLine;
        new AlertDialog.Builder(this)
                .setTitle("jsDelivr 加速")
                .setMessage(detail + "\n\n镜像只快 30% 以上时才会启用，否则走官方。")
                .setPositiveButton("重新探测", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        MainActivity.this.jsdActiveLine = "探测中";
                        probeJsdAccel();
                    }
                })
                .setNeutralButton("关闭加速", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        MainActivity.this.prefs.edit()
                                .putBoolean(PREF_JSD_ACCEL, false).apply();
                        if (MainActivity.this.cacheManager != null) {
                            MainActivity.this.cacheManager.setMirrorBase(null);
                        }
                        MainActivity.this.jsdActiveLine = "关";
                        Toast.makeText(MainActivity.this, "已关闭 jsDelivr 加速",
                                Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("返回", null)
                .show();
    }

    /**
     * 启动时探测两条线路（各一次 GET），镜像快 30% 以上才启用。
     * 探测在后台线程，未完成前 mirrorBase 为 null —— 请求照常走官方，不会卡首屏。
     */
    private void probeJsdAccel() {
        final CacheManager cm = this.cacheManager;
        if (cm == null) {
            return;
        }
        if (this.prefs == null || !this.prefs.getBoolean(PREF_JSD_ACCEL, false)) {
            cm.setMirrorBase(null);
            this.jsdActiveLine = "关";
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                long official = probeTtfb("https://" + CacheManager.JSD_HOST + JSD_PROBE_PATH);
                long mirror = probeTtfb(JSD_MIRROR_BASE + JSD_PROBE_PATH);
                jsdOfficialMs = official;
                jsdMirrorMs = mirror;
                boolean useMirror = mirror > 0
                        && (official <= 0 || mirror * 10L < official * 7L);
                cm.setMirrorBase(useMirror ? JSD_MIRROR_BASE : null);
                jsdActiveLine = useMirror ? "镜像" : (official > 0 ? "官方" : "关闭");
                PerfLog.i(TAG, "jsd probe: official=" + official + "ms mirror=" + mirror
                        + "ms -> " + jsdActiveLine);
            }
        }, "tk-jsd-probe").start();
    }

    /** 测一次 TTFB（毫秒）；非 200 或异常返回 -1。 */
    private static long probeTtfb(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setRequestProperty("User-Agent", "TavernKeep-probe");
            long t0 = System.nanoTime();
            int code = conn.getResponseCode();
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            return code == 200 ? ms : -1;
        } catch (Exception e) {
            return -1;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * 普通挂机的烧屏风险提示。
     *
     * <p>1fps 意味着画面每秒只刷新一次——远看像静止，而**静止画面恰恰是 OLED
     * 最容易留下残影的状态**（状态栏、固定悬浮球、聊天区边界都会累积）。用户
     * 很容易以为"降帧=省电=安全"，所以第一次选择时必须说清楚。</p>
     */
    private void showNormalIdleWarning() {
        new AlertDialog.Builder(this)
                .setTitle("普通挂机不防烧屏")
                .setMessage("普通挂机只是把帧率降到 1fps，画面仍然显示。\n\n"
                        + "画面长时间静止，恰恰是 OLED 最容易留下残影的状态"
                        + "（状态栏、固定按钮、聊天区边界都会累积）。\n\n"
                        + "短时间离开没问题；要长时间挂机，建议用「防烧屏挂机」——"
                        + "它会把屏幕变成纯黑，像素不发光，既省电也不烧屏。")
                .setPositiveButton("仍用普通挂机", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        MainActivity.this.prefs.edit()
                                .putBoolean(PREF_NORMAL_IDLE_WARNED, true).apply();
                        setIdleMode(IDLE_NORMAL);
                        Toast.makeText(MainActivity.this, idleModeLabel(),
                                Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("改用防烧屏", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        MainActivity.this.prefs.edit()
                                .putBoolean(PREF_NORMAL_IDLE_WARNED, true).apply();
                        setIdleMode(IDLE_BURNIN);
                        Toast.makeText(MainActivity.this, idleModeLabel(),
                                Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton("取消", null)
                .show();
    }

    private String idleModeLabel() {
        switch (idleMode()) {
            case IDLE_NORMAL:
                return "普通（1fps）";
            case IDLE_BURNIN:
                return "防烧屏（黑屏 1fps）";
            default:
                return "关";
        }
    }

    /**
     * 选择挂机模式。普通模式保持画面可见只锁 1fps；防烧屏模式额外套黑屏遮罩，
     * 需要上滑解除。两者帧率都是 1fps——页面每秒只重绘一帧，聊天生成仍正常进行。
     */
    private void showIdleModeDialog() {
        final int current = idleMode();
        String[] items = new String[]{
                (current == IDLE_OFF ? "✓ " : "") + "关闭（正常使用）",
                (current == IDLE_NORMAL ? "✓ " : "") + "普通挂机：画面保留，锁 1fps（不防烧屏）",
                (current == IDLE_BURNIN ? "✓ " : "") + "防烧屏挂机：黑屏零发光，锁 1fps"
        };
        new AlertDialog.Builder(this)
                .setTitle("挂机模式")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which == 1 && !MainActivity.this.prefs
                                .getBoolean(PREF_NORMAL_IDLE_WARNED, false)) {
                            // 第一次选普通挂机：讲清"静止画面反而更容易烧屏"
                            showNormalIdleWarning();
                            return;
                        }
                        int mode = which == 0 ? IDLE_OFF
                                : (which == 1 ? IDLE_NORMAL : IDLE_BURNIN);
                        setIdleMode(mode);
                        Toast.makeText(MainActivity.this, idleModeLabel(), Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 二级菜单：诊断、日志、网络排查。日常使用不需要进来。 */
    private void showDebugMenu() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        boolean monitorOn = this.prefs.getBoolean(PREF_PERF_MONITOR, false);
        boolean verbose = this.prefs.getBoolean(PREF_VERBOSE_LOG, false);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean batteryWhitelisted = pm != null
                && pm.isIgnoringBatteryOptimizations(getPackageName());
        String[] items = new String[]{
                monitorOn ? "性能监控：开（点击关闭）" : "性能监控：关（点击开启）",
                verbose ? "详细日志：开（点击关闭）" : "详细日志：关（点击开启）",
                "查看性能报告",
                "导出日志（含崩溃记录）",
                "查看运行日志",
                "网络：清空不可达域名",
                batteryWhitelisted ? "电池优化：已加入白名单（点击查看）"
                        : "电池优化：受限（点击加入白名单）"
        };
        new AlertDialog.Builder(this)
                .setTitle("调试与诊断")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialogInterface, int i) {
                        onDebugMenuItemSelected(i);
                    }
                })
                .setNegativeButton("返回", null)
                .show();
    }

    private void onDebugMenuItemSelected(int i) {
        switch (i) {
            case 0:
                boolean nowMon = !this.prefs.getBoolean(PREF_PERF_MONITOR, false);
                this.prefs.edit().putBoolean(PREF_PERF_MONITOR, nowMon).apply();
                if (nowMon) {
                    startPerfMonitor();
                    injectScripts(this.webView);
                    Toast.makeText(this, "性能监控已开启，日志写入 Android/data/.../files/perf",
                            Toast.LENGTH_LONG).show();
                } else {
                    PerfMonitor.stop();
                    Toast.makeText(this, "性能监控已关闭", Toast.LENGTH_SHORT).show();
                }
                return;
            case 1:
                boolean nowVerbose = !this.prefs.getBoolean(PREF_VERBOSE_LOG, false);
                this.prefs.edit().putBoolean(PREF_VERBOSE_LOG, nowVerbose).apply();
                PerfLog.setVerbose(nowVerbose);
                PerfLog.i(TAG, "verbose log toggled: " + nowVerbose);
                Toast.makeText(this, nowVerbose
                                ? "详细日志已开启（记录生命周期/页面加载/逐请求事件）"
                                : "详细日志已关闭",
                        Toast.LENGTH_SHORT).show();
                return;
            case 2:
                showPerfReport();
                return;
            case 3:
                exportPerfLog();
                return;
            case 4:
                showLogViewer();
                return;
            case 5:
                showSlowHostDialog();
                return;
            case 6:
                openBatteryOptimizationSettings();
                return;
            default:
        }
    }

    // ---------------- 联网更新 ----------------

    /**
     * 手动指定的更新源；null 表示自动选源。
     *
     * <p>自动选源会依次尝试内置候选并缓存 24 小时——更新域名换了也不会失联。</p>
     */
    private String updateBase() {
        String base = this.prefs == null ? null
                : this.prefs.getString(UpdateManager.PREF_UPDATE_BASE, null);
        return base == null || base.trim().isEmpty() ? null : base.trim();
    }

    /** 检查更新：拉 releases.json → 列出全部可选版本（不强制最新）。 */
    /**
     * 更新渠道切换。
     *
     * <p>正式版与调试版是包名、签名均不同的两个独立应用，可以同时安装。
     * 切换渠道只决定检查哪一份更新清单；安装另一渠道的 APK 时，Android 会把它
     * 作为新应用并行安装，不会覆盖当前版本，也不会迁移应用数据。</p>
     *
     * <p>注意：说明文字必须放在自定义 View 里，不能用 {@code setMessage}。
     * 部分 ROM 的 AlertDialog 在 message 较长时会把 {@code setItems} 的列表区
     * 压成 0 高度，结果是"只剩一个取消按钮"——1.8.14 的帧率对话框踩过同一个坑。</p>
     */
    private void showUpdateChannelDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        final String current = UpdateManager.channelOf(this.prefs);
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (20 * density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, 0, pad, 0);

        TextView desc = new TextView(this);
        desc.setText("正式版和调试版是包名与签名不同的两个独立应用，可以同时安装，"
                + "设置和缓存互不共享。\n\n"
                + "切换渠道只改变检查哪一份更新。安装另一渠道时会作为新应用并行安装，"
                + "不会覆盖当前版本，也不会继承当前版本的数据。\n\n"
                + "当前安装包类型：" + (BuildConfig.DEBUG ? "调试版" : "正式版"));
        desc.setTextSize(13);
        desc.setLineSpacing(3 * density, 1.0f);
        root.addView(desc);

        final String[] labels = new String[]{
                (UpdateManager.CHANNEL_STABLE.equals(current) ? "✓ " : "") + "正式版（发布用，已混淆）",
                (UpdateManager.CHANNEL_DEBUG.equals(current) ? "✓ " : "") + "调试版（未混淆，日志更详细）"
        };
        ListView listView = new ListView(this);
        listView.setAdapter(new ArrayAdapter<String>(this,
                android.R.layout.simple_list_item_1, labels));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (128 * density));
        lp.topMargin = (int) (6 * density);
        listView.setLayoutParams(lp);
        root.addView(listView);

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("更新渠道")
                .setView(root)
                .setNegativeButton("取消", null)
                .create();
        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int which, long id) {
                String ch = which == 0
                        ? UpdateManager.CHANNEL_STABLE : UpdateManager.CHANNEL_DEBUG;
                MainActivity.this.prefs.edit()
                        .putString(UpdateManager.PREF_UPDATE_CHANNEL, ch).apply();
                PerfLog.i(TAG, "update channel -> " + ch);
                Toast.makeText(MainActivity.this,
                        "更新渠道：" + UpdateManager.channelLabel(ch),
                        Toast.LENGTH_SHORT).show();
                dialog.dismiss();
            }
        });
        dialog.show();
    }

    private void checkUpdates() {
        final String manualBase = updateBase();
        Toast.makeText(this, "正在检查更新…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String channel = UpdateManager.channelOf(MainActivity.this.prefs);
                final String appId = UpdateManager.appIdFor(channel);
                try {
                    final UpdateManager.FetchResult r = UpdateManager.fetchFromAnySource(
                            MainActivity.this.prefs, manualBase, appId, BuildConfig.VERSION_CODE);
                    PerfLog.i(TAG, "check updates via " + r.base + " app=" + appId
                            + " (" + r.releases.size() + " releases)");
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            showReleaseList(r.releases, r.base, appId, channel);
                        }
                    });
                } catch (final Exception e) {
                    PerfLog.w(TAG, "check updates failed: " + e);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            showUpdateError(e, manualBase == null
                                    ? java.util.Arrays.toString(UpdateManager.DEFAULT_BASES)
                                    : manualBase, UpdateManager.appIdFor(
                                    UpdateManager.channelOf(MainActivity.this.prefs)));
                        }
                    });
                }
            }
        }, "tk-update").start();
    }

    /**
     * 拉起系统安装器。没有可用安装器时（部分定制 ROM 移除了安装界面，或设备策略禁止）
     * 给一条可操作的提示，而不是让异常直接崩掉 Activity。
     */
    private void installApk(java.io.File apk) {
        if (UpdateManager.install(this, apk)) {
            return;
        }
        if (isFinishing() || isDestroyed()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("无法启动安装器")
                .setMessage("系统没有响应该安装请求。请检查：\n\n"
                        + "• 设置 → 应用 → 特殊权限 → 安装未知应用，允许本应用\n"
                        + "• 部分定制系统移除了安装界面，需要改用文件管理器打开安装包")
                .setPositiveButton("知道了", null)
                .show();
    }

    /**
     * 安装包未通过包名或证书校验：拒绝安装。
     *
     * <p>同包名更新必须与当前应用证书完全一致；安装另一渠道时，必须使用
     * Tavernium 固定的正式版/调试版证书。出现不匹配通常只有两种可能：
     * 更新服务器被篡改，或者下载到了来历不明的安装包。</p>
     */
    private void showSignatureMismatchDialog(final java.io.File apk) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("安装包校验失败")
                .setMessage("下载到的安装包未通过 Tavernium 的包名或证书校验。\n\n"
                        + "只有两类安装包会被允许：\n"
                        + "• 与当前应用包名、签名完全一致的更新\n"
                        + "• 使用 Tavernium 正式版或调试版固定证书的独立应用\n\n"
                        + "可能原因：\n"
                        + "• 更新服务器被篡改，下发了伪造的安装包\n"
                        + "• 应用更换过签名，或调试密钥已经重新生成\n"
                        + "• 本机读不到应用签名（部分定制系统会这样）\n\n"
                        + "已停止安装，请确认来源后重新检查更新。")
                .setPositiveButton("知道了", null)
                .show();
    }

    private void showReleaseList(java.util.List<UpdateManager.Release> list, String base,
                                 String appId, String channel) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (list.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("没有可用版本")
                    .setMessage("更新源里没有列出任何版本。\n\n" + UpdateManager.releasesUrl(base, appId)
                            + "\n\n当前渠道：" + UpdateManager.channelLabel(channel))
                    .setPositiveButton("知道了", null)
                    .show();
            return;
        }
        final java.util.List<UpdateManager.Release> releases = list;
        String[] labels = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            UpdateManager.Release release = list.get(i);
            labels[i] = release.label(BuildConfig.VERSION_CODE,
                    UpdateManager.isCrossChannel(this, release.channel));
        }
        new AlertDialog.Builder(this)
                .setTitle("选择版本（" + UpdateManager.channelLabel(channel)
                        + " · 当前 " + BuildConfig.VERSION_NAME + "）")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        confirmUpdate(releases.get(which));
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showUpdateError(Exception e, String base, String appId) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("检查更新失败")
                .setMessage(e.getMessage() + "\n\n更新源：" + UpdateManager.releasesUrl(base, appId))
                .setPositiveButton("重试", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        checkUpdates();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmUpdate(final UpdateManager.Release release) {
        final boolean sameVersion = release.versionCode == BuildConfig.VERSION_CODE;
        final boolean downgrade = release.versionCode < BuildConfig.VERSION_CODE;
        final boolean crossChannel = UpdateManager.isCrossChannel(this, release.channel);
        final boolean reinstallSameApp = sameVersion && !crossChannel;
        StringBuilder msg = new StringBuilder();
        msg.append("版本：").append(release.versionName)
                .append(" (").append(release.versionCode).append(")\n");
        if (!release.date.isEmpty()) {
            msg.append("日期：").append(release.date).append('\n');
        }
        if (release.size > 0) {
            msg.append("大小：").append(UpdateManager.formatSize(release.size)).append('\n');
        }
        if (!release.channel.isEmpty()) {
            msg.append("通道：").append(release.channel).append('\n');
        }
        if (!release.notes.isEmpty()) {
            msg.append("\n").append(release.notes);
        }
        if (crossChannel) {
            msg.append("\n\n注意：这是")
                    .append(UpdateManager.channelLabel(release.channel))
                    .append("安装包，与当前安装的")
                    .append(BuildConfig.DEBUG ? "调试版" : "正式版")
                    .append("是两个独立应用。\n\n")
                    .append("正式版和调试版使用不同包名与签名，无法互相覆盖。继续后会")
                    .append("作为新应用并行安装：\n")
                    .append("• 当前版本不会被替换\n")
                    .append("• 设置、缓存和登录状态不会共享\n")
                    .append("• 安装后桌面可能同时出现 Tavernium 与 Tavernium Dev\n\n")
                    .append("确认不再需要当前版本时，可以在安装完成后手动卸载。");
        } else if (sameVersion) {
            msg.append("\n\n当前已安装同一版本。重装会覆盖现有安装，")
                    .append("应用内设置与缓存都保留。\n\n")
                    .append("适用场景：\n")
                    .append("• 怀疑安装包损坏，需要重新装一遍\n")
                    .append("• 安装失败后重新下载一份干净的包\n\n")
                    .append("部分系统会拒绝安装同版本号；若提示失败，请先卸载再装。");
        } else if (downgrade) {
            msg.append("\n\n注意：这是比当前更旧的版本。Android 不允许同一应用直接降级，")
                    .append("需要先卸载当前版本（会丢失应用内设置与缓存）。");
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle((reinstallSameApp ? "重新安装 " : "安装 ") + release.versionName)
                .setMessage(msg.toString())
                .setPositiveButton(reinstallSameApp ? "重新安装" : "下载并安装",
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                startUpdateDownload(release, false);
                            }
                        })
                .setNegativeButton("取消", null);
        if (sameVersion) {
            // 排查"装不上 / 包损坏"时，先丢掉本地副本再来一遍
            builder.setNeutralButton("重新下载", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface dialog, int which) {
                    startUpdateDownload(release, true);
                }
            });
        }
        builder.show();
    }

    private void startUpdateDownload(final UpdateManager.Release release) {
        startUpdateDownload(release, false);
    }

    private void startUpdateDownload(final UpdateManager.Release release,
                                     final boolean forceRedownload) {
        if (!UpdateManager.canInstall(this)) {
            new AlertDialog.Builder(this)
                    .setTitle("需要安装权限")
                    .setMessage("系统尚未允许本应用安装应用。请在接下来的设置页里为「Tavernium」打开"
                            + "「允许从此来源安装应用」，然后回到这里重新下载。")
                    .setPositiveButton("去设置", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            UpdateManager.openInstallSettings(MainActivity.this);
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        final ProgressBar bar = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(0);
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("正在下载 " + release.versionName)
                .setView(bar)
                .setCancelable(false)
                .setNegativeButton("取消下载", null)
                .create();
        final java.util.concurrent.atomic.AtomicBoolean cancel =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                cancel.set(true);
            }
        });
        dialog.show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final java.io.File apk = UpdateManager.download(MainActivity.this, release,
                            new UpdateManager.Progress() {
                                @Override
                                public void onProgress(int percent, long done, long total) {
                                    runOnUiThread(new Runnable() {
                                        @Override
                                        public void run() {
                                            bar.setProgress(percent);
                                        }
                                    });
                                }
                            }, cancel, forceRedownload);
                    PerfLog.i(TAG, "update downloaded: " + apk.getName()
                            + " " + apk.length() + "B");
                    // 签名校验：同包名更新必须与当前证书一致；另一渠道则必须匹配
                    // 固定的正式版/调试版证书指纹。两者都通过才交给系统安装器。
                    final boolean trusted = UpdateManager.verifyApkForInstall(
                            MainActivity.this, apk);
                    PerfLog.i(TAG, "update signature trusted: " + trusted);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            dialog.dismiss();
                            if (trusted) {
                                installApk(apk);
                            } else {
                                showSignatureMismatchDialog(apk);
                            }
                        }
                    });
                } catch (final Exception e) {
                    PerfLog.w(TAG, "update download failed: " + e);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            dialog.dismiss();
                            if (!isFinishing() && !isDestroyed()) {
                                new AlertDialog.Builder(MainActivity.this)
                                        .setTitle("下载失败")
                                        .setMessage(String.valueOf(e.getMessage()))
                                        .setPositiveButton("知道了", null)
                                        .show();
                            }
                        }
                    });
                }
            }
        }, "tk-update-dl").start();
    }

    /** 下载走独立线程，边下边写盘，不再把整个文件读进内存（聊天记录导出可能几十 MB）。 */
    private void downloadToLocal(final String url, final String userAgent,
                                 final String contentDisposition, final String mimeType) {
        // blob: 是页面内存块的临时别名，不是网络地址；HttpURLConnection 会在协议解析阶段
        // 直接抛 "unknown protocol: blob"，连请求都发不出去。data: 同理。
        if (url != null && url.startsWith("blob:")) {
            saveBlobUrlInPage(url, mimeType);
            return;
        }
        if (url != null && url.startsWith("data:")) {
            saveDataUrl(url, mimeType);
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                InputStream in = null;
                try {
                    PerfLog.i(TAG, "download start: " + TextKit.shortUrl(url));
                    in = openDownloadStream(url, userAgent);
                    final String name = TextKit.guessFileName(url, contentDisposition, mimeType);
                    saveStreamToDownloads(name, mimeType, in);
                    PerfLog.i(TAG, "download done: " + name);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(MainActivity.this, "已保存到下载/SillyTavern：" + name,
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                } catch (final Exception e) {
                    PerfLog.w(TAG, "download failed: " + e.getMessage() + " url=" + TextKit.shortUrl(url));
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(MainActivity.this, "下载失败：" + e.getMessage(),
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                } finally {
                    closeQuietly(in);
                }
            }
        }).start();
    }

    /**
     * blob: 下载的兜底路径。
     *
     * <p>正常情况页面里的 click 钩子先拦下：它能拿到 {@code a.download} 的真实文件名，
     * 转成 base64 后经桥交回来。钩子拦不住的有三种情况——{@code a.click()} 作用在
     * 未插入 DOM 的游离节点上（事件不会冒泡到 document）、元素在 shadow DOM 里、
     * 或者注入脚本没跑到。这时 WebView 仍会把 blob URL 抛给 DownloadListener，
     * 只能回声进页面 fetch 一次再经桥取回；代价是文件名只能按 MIME 猜。</p>
     */
    private void saveBlobUrlInPage(final String url, final String mimeType) {
        final WebView wv = this.webView;
        if (wv == null) {
            toastMain("下载失败：页面已关闭");
            return;
        }
        final String token = this.bridgeSession.tokenFor(wv.getUrl(), this.serverUrl);
        if (token.isEmpty()) {
            PerfLog.w(TAG, "blob download refused: untrusted page "
                    + TextKit.shortUrl(wv.getUrl()));
            toastMain("下载失败：当前页面不允许保存文件");
            return;
        }
        final String mime = (mimeType == null || mimeType.isEmpty())
                ? "application/octet-stream" : mimeType;
        String ext = TextKit.extensionFromMime(mime);
        final String name = "tavernium-"
                + new java.text.SimpleDateFormat("MMdd-HHmmss", Locale.US)
                .format(new java.util.Date())
                + (ext == null ? "" : "." + ext);
        String js = "(function(){try{fetch(" + TextKit.jsQuote(url) + ").then(function(r){"
                + "if(!r.ok)throw new Error('http '+r.status);return r.blob();}).then(function(b){"
                + "var fr=new FileReader();"
                + "fr.onload=function(){try{var s=String(fr.result||'');var i=s.indexOf(',');"
                + "if(i<0)throw new Error('empty');"
                + "window.TavernKeep.saveBlob(" + TextKit.jsQuote(token) + ","
                + TextKit.jsQuote(name) + ",b.type||" + TextKit.jsQuote(mime)
                + ",s.slice(i+1));}catch(e){"
                + "console.error('[tk] blob save failed '+(e&&e.message));}};"
                + "fr.onerror=function(){console.error('[tk] blob read failed');};"
                + "fr.readAsDataURL(b);}).catch(function(e){"
                + "console.error('[tk] blob fetch failed '+(e&&e.message));});"
                + "}catch(e){console.error('[tk] blob fallback error '+(e&&e.message));}})();";
        PerfLog.i(TAG, "blob download via page: " + TextKit.shortUrl(url)
                + " name=" + name);
        try {
            wv.evaluateJavascript(js, null);
        } catch (Exception e) {
            PerfLog.w(TAG, "blob fallback evaluate failed: " + e.getMessage());
            toastMain("下载失败：无法读取页面数据");
        }
    }

    /** data: URL 直接解码写盘；它同样不是网络地址，交给 HttpURLConnection 也打不开。 */
    private void saveDataUrl(final String url, final String mimeType) {
        final String raw = url;
        final String hint = mimeType;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    int comma = raw.indexOf(',');
                    if (comma < 0) {
                        throw new IOException("data URL 缺少内容");
                    }
                    String meta = raw.substring(5, comma);
                    String payload = raw.substring(comma + 1);
                    boolean base64 = meta.toLowerCase(Locale.ROOT).contains(";base64");
                    String mime = hint;
                    if (mime == null || mime.isEmpty()) {
                        int semi = meta.indexOf(';');
                        mime = (semi >= 0 ? meta.substring(0, semi) : meta).trim();
                    }
                    if (mime == null || mime.isEmpty()) {
                        mime = "application/octet-stream";
                    }
                    byte[] data = base64
                            // 0 即 Base64.DEFAULT；桩里只有方法没有常量，行为一致
                            ? Base64.decode(payload, 0)
                            // URLDecoder 把 + 当空格，data URL 里 + 是字面量，先保护起来
                            : java.net.URLDecoder.decode(payload.replace("+", "%2B"), "UTF-8")
                            .getBytes(StandardCharsets.UTF_8);
                    String ext = TextKit.extensionFromMime(mime);
                    final String name = "tavernium-"
                            + new java.text.SimpleDateFormat("MMdd-HHmmss", Locale.US)
                            .format(new java.util.Date())
                            + (ext == null ? "" : "." + ext);
                    saveStreamToDownloads(name, mime, new ByteArrayInputStream(data));
                    PerfLog.i(TAG, "data download done: " + name + " (" + data.length + "B)");
                    toastMain("已保存到下载/SillyTavern：" + name);
                } catch (Exception e) {
                    PerfLog.w(TAG, "data download failed: " + e.getMessage());
                    toastMain("下载失败：" + e.getMessage());
                }
            }
        }).start();
    }

    /** 同源下载以 WebView 会话身份直连（Cookie 登录的服务器否则会 401/403）；外站照旧走 CacheManager。 */
    InputStream openDownloadStream(String url, String userAgent) throws IOException {
        String ua = userAgent == null || userAgent.isEmpty() ? this.userAgent : userAgent;
        // 跳转手动跟随：同源目标继续带凭据，外站目标交给 CacheManager（不带 Cookie）
        for (int hop = 0; sameServerOrigin(url); hop++) {
            if (hop >= 5) {
                throw new IOException("too many redirects");
            }
            HttpURLConnection conn = openServerConnection(url, ua);
            int code = conn.getResponseCode();
            storeResponseCookies(url, conn);
            if (code >= 200 && code < 300) {
                return conn.getInputStream();
            }
            String location = conn.getHeaderField("Location");
            conn.disconnect();
            if (code < 300 || code >= 400 || location == null) {
                throw new IOException("HTTP " + code);
            }
            url = new URL(new URL(url), location).toString();
        }
        return this.cacheManager.fetchStream(url, "GET", ua, this.authUser, this.authPass);
    }

    void saveBlobToLocal(final String name, final String mimeType, final String base64) {
        // 文件名来自页面里的 a.download，可以带 ../ 或绝对路径；不消毒就会写到下载目录之外。
        final String safeName = TextKit.sanitizeFileName(name);
        // 本方法由 JS bridge 线程调用（无 Looper），Toast 必须回主线程
        if (base64 == null || base64.isEmpty()) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Toast.makeText(MainActivity.this, "保存失败：文件内容为空",
                            Toast.LENGTH_SHORT).show();
                }
            });
            return;
        }
        if (base64.length() > MAX_BLOB_BASE64_CHARS) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    // base64 是原文的 4/3，上限换算成文件大小才符合用户直觉
                    Toast.makeText(MainActivity.this, "保存失败：文件过大（超过 "
                                    + (MAX_BLOB_BASE64_CHARS / (1024 * 1024) * 3 / 4) + "MB 上限）",
                            Toast.LENGTH_LONG).show();
                }
            });
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    byte[] data = Base64.decode(base64, 0);
                    saveStreamToDownloads(safeName, mimeType, new ByteArrayInputStream(data));
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(MainActivity.this, "已保存到下载/SillyTavern：" + safeName,
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(MainActivity.this, "保存失败：" + e.getMessage(),
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            }
        }).start();
    }


    /** 流式写入下载目录，常量级内存占用。 */
    private void saveStreamToDownloads(String name, String mime, InputStream in)
            throws IOException {
        // 入口统一消毒：name 既可能来自 JS 的 a.download（saveBlobToLocal），
        // 也可能来自服务器的 Content-Disposition（downloadToLocal → guessFileName），
        // 后者是攻击者可控的。两个写入分支（MediaStore / 公开目录）都必须用消毒后的名字，
        // 否则 _display_name 会被塞进原始恶意串（路径穿越、超长、非法字符）。
        name = TextKit.sanitizeFileName(name);
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues();
            values.put("_display_name", name);
            values.put("mime_type", mime == null ? "application/octet-stream" : mime);
            values.put("relative_path", Environment.DIRECTORY_DOWNLOADS + "/SillyTavern");
            values.put("is_pending", Integer.valueOf(1));
            Uri uri = getContentResolver()
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new IOException("无法创建下载文件");
            }
            boolean ok = false;
            try {
                OutputStream os = getContentResolver().openOutputStream(uri);
                if (os == null) {
                    throw new IOException("无法打开输出流");
                }
                try {
                    copy(in, os);
                    os.flush();
                } finally {
                    closeQuietly(os);
                }
                values.clear();
                values.put("is_pending", Integer.valueOf(0));
                getContentResolver().update(uri, values, null, null);
                ok = true;
            } finally {
                if (!ok) {
                    // 否则留下一条 is_pending=1 的半成品记录
                    try {
                        getContentResolver().delete(uri, null, null);
                    } catch (Exception ignored) {
                    }
                }
            }
            return;
        }
        // 低版本走公开下载目录；name 已在入口消毒过，拼出来的路径一定在 dir 之内
        File dir = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), "SillyTavern");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法创建目录");
        }
        FileOutputStream fos = new FileOutputStream(new File(dir, name));
        try {
            copy(in, fos);
            fos.flush();
        } finally {
            closeQuietly(fos);
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) {
            return;
        }
        try {
            c.close();
        } catch (IOException ignored) {
        }
    }


    /**
     * 启动时异步预解析服务器域名：与 WebView 初始化并行。
     * 首个请求不必再等 DNS（国内递归解析偶尔要几百毫秒到数秒），
     * 同时把解析耗时写进日志——启动慢时能直接看出是不是 DNS 的锅。
     */
    private void warmUpDns(final String url) {
        if (url == null || url.isEmpty()) {
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String host = new java.net.URL(url).getHost();
                    long t0 = System.nanoTime();
                    java.net.InetAddress[] addrs = java.net.InetAddress.getAllByName(host);
                    long ms = (System.nanoTime() - t0) / 1_000_000L;
                    PerfLog.i(TAG, "dns warmup " + host + " -> "
                            + (addrs == null ? 0 : addrs.length) + " addrs in " + ms + "ms");
                } catch (Exception e) {
                    PerfLog.w(TAG, "dns warmup failed: " + e.getMessage());
                }
            }
        }, "tk-dns").start();
    }



    public static class WebAppInterface {
        private final MainActivity activity;

        WebAppInterface(MainActivity mainActivity) {
            this.activity = mainActivity;
        }

        @JavascriptInterface
        public void saveBlob(String token, String name, String mime, String base64) {
            MainActivity mainActivity = this.activity;
            if (mainActivity == null) {
                return;
            }
            if (!mainActivity.isTrustedPage(token)) {
                PerfLog.w("TavernKeep", "saveBlob rejected: untrusted page "
                        + TextKit.shortUrl(mainActivity.lastMainUrl));
                return;
            }
            mainActivity.saveBlobToLocal(name, mime, base64);
        }

        @JavascriptInterface
        public void noteNetActivity(String token) {
            MainActivity mainActivity = this.activity;
            if (mainActivity == null) {
                return;
            }
            if (!mainActivity.isTrustedPage(token)) {
                return;
            }
            mainActivity.acquireNetWakeLock();
        }

        /** 页面所有在途请求已结束：立即释放按需唤醒锁，不必等它自然过期。 */
        @JavascriptInterface
        public void netIdle(String token) {
            MainActivity mainActivity = this.activity;
            if (mainActivity == null || !mainActivity.isTrustedPage(token)) {
                return;
            }
            mainActivity.releaseNetWakeLock();
        }

        @JavascriptInterface
        public void replyReady(final String token, final String event) {
            final MainActivity current = this.activity;
            if (current == null || !current.isTrustedPage(token)) {
                return;
            }
            current.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    // 跨线程投递后再次检查；导航、退出或修改服务器会使旧凭证失效。
                    if (!current.isDestroyed() && current.isTrustedPage(token)
                            && current.replyNotifier != null) {
                        current.replyNotifier.replyReady(event,
                                current.prefs.getBoolean(PREF_REPLY_NOTIFICATIONS, false),
                                current.activityResumed, current.isBurnInIdle());
                    }
                }
            });
        }
    }

    /**
     * JS 接口校验：主文档必须与服务器同源，并持有本次导航生成的凭证。
     *
     * <p>普通网页导航已经由 {@code shouldOverrideUrlLoading} 挡在系统浏览器里，
     * 跨域 iframe 即使拿到原生对象，也无法取得主文档闭包中的凭证。</p>
     */
    private boolean isTrustedPage(String token) {
        return this.bridgeSession.accepts(token, this.lastMainUrl, this.serverUrl);
    }

    /* 按需唤醒：有网络请求时短暂持有 CPU 唤醒锁，空闲即放，让系统深度休眠省电。
       锁的剩余时间还很长时不再反复 release/acquire，减少系统调用抖动。 */
    private void acquireNetWakeLock() {
        try {
            if (this.netWakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm == null) {
                    return;
                }
                this.netWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        "tavernkeep:net_wake");
                this.netWakeLock.setReferenceCounted(false);
            }
            synchronized (this) {
                long now = System.currentTimeMillis();
                if (this.netWakeLock.isHeld() && this.netWakeLockExpiry - now > NET_WAKELOCK_RENEW_MS) {
                    return;
                }
                if (this.netWakeLock.isHeld()) {
                    this.netWakeLock.release();
                }
                this.netWakeLock.acquire(NET_WAKELOCK_MS);
                this.netWakeLockExpiry = now + NET_WAKELOCK_MS;
                PerfLog.i(TAG, "net wake lock acquired/renewed " + (NET_WAKELOCK_MS / 1000L) + "s");
            }
        } catch (Exception unused) {
        }
    }

    private void releaseNetWakeLock() {
        synchronized (this) {
            if (this.netWakeLock != null && this.netWakeLock.isHeld()) {
                try {
                    this.netWakeLock.release();
                    PerfLog.i(TAG, "net wake lock released");
                } catch (Exception ignored) {
                }
            }
            this.netWakeLockExpiry = 0L;
        }
    }

    @Override
    protected void onActivityResult(int i, int i2, Intent intent) {
        if (i == FILE_CHOOSER_REQUEST) {
            if (this.filePathCallback == null) {
                return;
            }
            Uri[] uriArr = null;
            if (i2 == RESULT_OK && intent != null) {
                if (intent.getClipData() != null) {
                    int itemCount = intent.getClipData().getItemCount();
                    uriArr = new Uri[itemCount];
                    for (int i3 = 0; i3 < itemCount; i3++) {
                        uriArr[i3] = intent.getClipData().getItemAt(i3).getUri();
                    }
                } else if (intent.getData() != null) {
                    uriArr = new Uri[]{intent.getData()};
                }
                // 单选的 <input> 只接受一个文件，系统选择器仍可能回多个
                if (uriArr != null && uriArr.length > 1 && !this.fileChooserMultiple) {
                    uriArr = new Uri[]{uriArr[0]};
                }
            }
            this.filePathCallback.onReceiveValue(uriArr);
            this.filePathCallback = null;
            return;
        }
        super.onActivityResult(i, i2, intent);
    }

    static Intent fileChooserIntent(WebChromeClient.FileChooserParams params) {
        Intent intent = new Intent("android.intent.action.OPEN_DOCUMENT");
        intent.addCategory("android.intent.category.OPENABLE");
        intent.setType("*/*");
        try {
            if (params.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                intent.putExtra(EXTRA_ALLOW_MULTIPLE, true);
            }
        } catch (Exception unused) {
        }
        return intent;
    }

    private void showCustomView(View view, WebChromeClient.CustomViewCallback callback) {
        if (this.customView != null) {
            callback.onCustomViewHidden();
            return;
        }
        this.customView = view;
        this.customViewCallback = callback;
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                WindowInsetsController controller = insetsController();
                if (controller != null) {
                    controller.hide(WindowInsets.Type.systemBars());
                    controller.setSystemBarsBehavior(
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            } catch (Exception unused) {
            }
        } else {
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        window.addContentView(view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void hideCustomView() {
        View view = this.customView;
        if (view == null) {
            return;
        }
        ViewGroup parent = (ViewGroup) view.getParent();
        if (parent != null) {
            parent.removeView(view);
        }
        this.customView = null;
        WebChromeClient.CustomViewCallback callback = this.customViewCallback;
        this.customViewCallback = null;
        if (callback != null) {
            callback.onCustomViewHidden();
        }
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                WindowInsetsController controller = insetsController();
                if (controller != null) {
                    controller.show(WindowInsets.Type.navigationBars());
                }
            } catch (Exception unused) {
            }
        } else {
            View decor = window.getDecorView();
            decor.setSystemUiVisibility(decor.getSystemUiVisibility()
                    & ~View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    & ~View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
        // 视频全屏期间状态栏被强制藏掉，退出后要按用户设置恢复：
        // 常显就显示，隐藏就继续隐藏，正处于黑屏挂机则保持全黑。
        applyStatusBarVisibility();
    }

    private void startKeepAliveService() {
        Intent intent = new Intent(this, KeepAliveService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
    }

    /** 开启性能监控：启动采样 + 注册 JS 探针 + 立即播种一次探针脚本。 */
    private void startPerfMonitor() {
        PerfMonitor.setJsProbe(makeJsProbe());
        PerfMonitor.start(this);
        WebView wv = this.webView;
        if (wv != null) {
            wv.evaluateJavascript(PERF_PROBE_SEED, null);
        }
    }

    /**
     * JS 探针：由 PerfMonitor 的采样线程调用。
     * evaluateJavascript 必须经 UI 线程发起（回值回调也在 UI 线程），
     * 因此这里 post 到主线程执行、由采样线程用 latch 等待，避免死锁；400ms 超时兜底。
     */
    private PerfMonitor.JsProbe makeJsProbe() {
        return new PerfMonitor.JsProbe() {
            @Override
            public String probe() {
                WebView wv = MainActivity.this.webView;
                Handler h = MainActivity.this.handler;
                if (wv == null || h == null) {
                    return null;
                }
                final CountDownLatch latch = new CountDownLatch(1);
                final String[] out = new String[1];
                h.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            wv.evaluateJavascript(PERF_PROBE_JS,
                                    new ValueCallback<String>() {
                                        @Override
                                        public void onReceiveValue(String value) {
                                            out[0] = value;
                                            latch.countDown();
                                        }
                                    });
                        } catch (Exception e) {
                            latch.countDown();
                        }
                    }
                });
                try {
                    if (!latch.await(400L, TimeUnit.MILLISECONDS)) {
                        return null;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
                return out[0];
            }
        };
    }

    private void showPerfReport() {
        final String report = PerfMonitor.report();
        ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setText(report);
        tv.setTextSize(12f);
        int pad = (int) (getResources().getDisplayMetrics().density * 12f);
        tv.setPadding(pad, pad, pad, pad);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("性能报告")
                .setView(sv)
                .setPositiveButton("导出日志", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        exportPerfLog();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 应用内查看日志尾部（最近 32KB），不必导出到文件再找工具看。 */
    private void showLogViewer() {
        String text = PerfLog.tail(32 * 1024);
        if (text.isEmpty()) {
            Toast.makeText(this, "暂无日志", Toast.LENGTH_SHORT).show();
            return;
        }
        final ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(10f);
        int pad = (int) (getResources().getDisplayMetrics().density * 8f);
        tv.setPadding(pad, pad, pad, pad);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("运行日志（尾部 " + (text.length() / 1024) + " KB）")
                .setView(sv)
                .setPositiveButton("导出", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        exportPerfLog();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
        // 打开就停在最新的一条
        sv.post(new Runnable() {
            @Override
            public void run() {
                sv.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    /**
     * 把运行日志（含轮转文件）和最近的崩溃记录打成一个 zip，写入 下载/SillyTavern/。
     *
     * <p>打包而不是逐个文件写：{@code .log} 这类扩展名在不同 ROM 的 MediaStore 上
     * 表现不一致，逐个写会出现"只导出了 crash、运行日志悄悄丢了"的情况；而且
     * 一次写入也避免用户拿到一堆散文件不知道怎么回传。</p>
     */
    private void exportPerfLog() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    // 队列里的日志可能还没落盘，先等它写完再读文件
                    PerfLog.flushAndWait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                final java.util.List<File> logs = PerfLog.logFiles();
                final java.util.List<File> crashes = CrashReporter.recentCrashFiles(MainActivity.this, 5);
                if (logs.isEmpty() && crashes.isEmpty()) {
                    toastMain("暂无日志可导出");
                    return;
                }
                java.util.List<File> all = new java.util.ArrayList<File>(logs);
                all.addAll(crashes);
                String stamp = new java.text.SimpleDateFormat("MMdd-HHmm", Locale.US)
                        .format(new java.util.Date());
                String name = "tavernium-logs-" + stamp + ".zip";
                File tmp = null;
                try {
                    tmp = LogBundle.build(new File(getCacheDir(), "logexport"), all,
                            buildLogManifest(logs.size(), crashes.size()));
                    InputStream in = new FileInputStream(tmp);
                    try {
                        saveStreamToDownloads(name, "application/zip", in);
                    } finally {
                        closeQuietly(in);
                    }
                    toastMain("已导出 " + all.size() + " 项日志（运行日志 "
                            + logs.size() + " + 崩溃记录 " + crashes.size()
                            + "）到 下载/SillyTavern/" + name);
                } catch (final Exception e) {
                    PerfLog.w(TAG, "export bundle failed: " + e.getMessage());
                    // 打包失败时退回逐个文件，至少把崩溃堆栈带出去
                    exportLooseFiles(logs, crashes);
                } finally {
                    if (tmp != null) {
                        tmp.delete();
                    }
                }
            }
        }).start();
    }

    /** 压缩包内的说明：谁、什么版本、什么时候导的，回传后不用再问一遍。 */
    private String buildLogManifest(int perfCount, int crashCount) {
        StringBuilder sb = new StringBuilder(320);
        sb.append("Tavernium 日志包\n");
        sb.append("导出时间：").append(new java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss Z", Locale.US).format(new java.util.Date())).append('\n');
        sb.append("应用版本：").append(BuildConfig.VERSION_NAME)
                .append(" (").append(BuildConfig.VERSION_CODE).append(")\n");
        sb.append("系统：Android ").append(Build.VERSION.RELEASE)
                .append(" / SDK ").append(Build.VERSION.SDK_INT).append('\n');
        sb.append("机型：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("服务器：").append(TextKit.shortUrl(this.serverUrl)).append('\n');
        sb.append("运行日志：").append(perfCount).append(" 个\n");
        sb.append("崩溃记录：").append(crashCount).append(" 个\n\n");
        sb.append("perf.log     最新运行日志\n");
        sb.append("perf.log.1/2 更早的轮转日志（崩溃常发生在这里面）\n");
        sb.append("crash-*.txt  崩溃堆栈\n");
        return sb.toString();
    }

    /**
     * 兜底导出：压缩包写不进去时逐个文件复制。
     *
     * <p>每个文件独立成败，提示里如实报个数——旧实现无论成功与否都先写 detail，
     * 失败时也会提示"已导出 xxx.log"，用户去目录里却找不到，只能认为日志丢了。</p>
     */
    private void exportLooseFiles(java.util.List<File> logs, java.util.List<File> crashes) {
        String stamp = new java.text.SimpleDateFormat("MMdd-HHmm", Locale.US)
                .format(new java.util.Date());
        int ok = 0;
        for (File f : logs) {
            // 兜底路径统一用 .txt：某些 ROM 的 MediaStore 对 .log 会拒绝或改名，
            // 而 .txt 是 Downloads 集合里兼容性最好的文本类型
            String base = f.getName();
            if (base.endsWith(".log")) {
                base = base.substring(0, base.length() - 4);
            }
            ok += copyToDownloads(f, "tavernium-perf-" + stamp + "-" + base + ".txt");
        }
        for (File f : crashes) {
            ok += copyToDownloads(f, "tavernium-" + f.getName());
        }
        final int total = logs.size() + crashes.size();
        if (ok == 0) {
            toastMain("导出失败：下载目录不可写");
        } else if (ok < total) {
            toastMain("部分导出成功（" + ok + "/" + total + "），其余写入失败");
        } else {
            toastMain("已导出 " + ok + " 个文件到 下载/SillyTavern/");
        }
    }

    /** 后台线程收尾用：统一回主线程弹提示。 */
    private void toastMain(final String text) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(MainActivity.this, text, Toast.LENGTH_LONG).show();
            }
        });
    }

    /** 复制单个文件到下载目录，成功返回 1，失败返回 0 并记日志（不中断其余文件）。 */
    private int copyToDownloads(File file, String name) {
        InputStream in = null;
        try {
            in = new FileInputStream(file);
            saveStreamToDownloads(name, "text/plain", in);
            return 1;
        } catch (Exception e) {
            PerfLog.w(TAG, "export failed: " + name + " " + e.getMessage());
            return 0;
        } finally {
            closeQuietly(in);
        }
    }

    @Override
    public void onBackPressed() {
        handleBackKey();
    }

    @Override
    public boolean onKeyDown(int i, KeyEvent keyEvent) {
        if (i == KeyEvent.KEYCODE_BACK) {
            return true;
        }
        return super.onKeyDown(i, keyEvent);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent keyEvent) {
        if (keyEvent.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (keyEvent.getAction() == KeyEvent.ACTION_UP && keyEvent.getRepeatCount() == 0) {
                handleBackKey();
            }
            return true;
        }
        return super.dispatchKeyEvent(keyEvent);
    }

    /**
     * 返回键的唯一处理入口（原先 onBackPressed / onKeyDown / dispatchKeyEvent 三处
     * 各写一遍，改一处容易漏另一处，这里合并）。
     *
     * <p>返回键固定是菜单入口，不再跟随网页历史：SillyTavern 是单页应用，历史栈
     * 时有时无，同一手势一会儿后退一会儿弹菜单，用户无法预期。需要网页后退时从
     * 菜单第一项「返回上一级」走，路径唯一。</p>
     *
     * <p>唯一例外是全屏视频：此时返回先退出全屏，否则播放器没有其它退出方式。</p>
     */
    private void handleBackKey() {
        if (this.customView != null) {
            hideCustomView();
            return;
        }
        showMenuDialog();
    }

    /**
     * 屏幕配置变化（旋转、折叠屏展开、深色模式、字体缩放）的兜底。
     *
     * <p>manifest 里把这些变化声明成自己处理（configChanges），Activity 不重建、
     * WebView 不重载，正在聊的页面状态得以保留。这里只做必要的刷新：
     * 重算上滑解锁阈值（随屏高变化）、重新应用帧率（旋转后刷新率可能变）。
     * 网页本身的主题/布局交给 SillyTavern 前端自行响应，不在此干预。</p>
     */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        PerfLog.d(TAG, "onConfigurationChanged: orientation=" + newConfig.orientation
                + ", uiMode=" + Integer.toHexString(newConfig.uiMode));
        recalcIdleUnlockDistance();
        try {
            applyFrameRateLimit(effectiveFrameRate());
        } catch (Exception e) {
            PerfLog.w(TAG, "applyFrameRateLimit on config change failed: " + e);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        PerfLog.d(TAG, "onStart, pendingRecovery=" + this.pendingWebViewRecovery);
        // 后台期间渲染进程被系统回收/崩溃：旧实例已在 onRenderProcessGone 里销毁，
        // 这里回前台后重建 WebView 并重新加载服务器地址。
        if (this.pendingWebViewRecovery) {
            this.pendingWebViewRecovery = false;
            WebView dead = this.webView;
            if (dead != null) {
                ViewGroup parent = (ViewGroup) dead.getParent();
                if (parent != null) {
                    parent.removeView(dead);
                }
            }
            createWebView();
            return;
        }
        WebView wv = this.webView;
        if (wv == null) {
            return;
        }
        // 回到前台：恢复绘制
        wv.setVisibility(View.VISIBLE);
        if (this.webViewPaused) {
            this.webViewPaused = false;
            wv.onResume();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        PerfLog.d(TAG, "onPause");
        if (this.customView != null) {
            hideCustomView();
        }
        // 旧代码在这里还 injectScripts 一次，但 onResume 本来就会注入——纯属一次多余的
        // 跨进程 evaluateJavascript IPC。心跳 runnable 也已在别处覆盖，这里不再补注入。
        this.activityResumed = false;
        if (this.idleController != null) this.idleController.pause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        PerfLog.d(TAG, "onResume");
        this.activityResumed = true;
        if (this.replyNotifier != null && !isBurnInIdle() && this.replyNotifier.screenAvailable()) {
            this.replyNotifier.clear();
        }
        WebView wv = this.webView;
        if (wv != null) {
            wv.onResume();
            this.webViewPaused = false;
            // 挂机中回前台：WebView 保持不可见，只显示黑屏遮罩
            wv.setVisibility(isBurnInIdle() ? View.INVISIBLE : View.VISIBLE);
            injectScripts(wv);
            applyIdleMode(idleMode());
        }
    }

    /**
     * 退到后台时让 WebView 不可见：渲染进程不再为没人看的画面持续合成帧，
     * 这是后台空转最直接的一处 CPU 来源。JS 定时器不受影响，后台生成继续。
     */
    @Override
    protected void onStop() {
        super.onStop();
        boolean pauseBg = this.prefs.getBoolean(PREF_PAUSE_IN_BACKGROUND, false);
        PerfLog.d(TAG, "onStop, pauseBg=" + pauseBg);
        WebView wv = this.webView;
        if (wv == null) {
            return;
        }
        wv.setVisibility(View.INVISIBLE);
        if (pauseBg) {
            this.webViewPaused = true;
            wv.onPause();
        }
    }

    /** 系统内存压力分级回调：配合 jsHeap 一起看，能提前发现被 LMK 杀的征兆。 */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        PerfLog.w(TAG, "onTrimMemory level=" + level
                + ", javaHeap=" + (Runtime.getRuntime().totalMemory()
                - Runtime.getRuntime().freeMemory()) / 1048576L + "MB");
    }

    @Override
    protected void onDestroy() {
        this.bridgeSession.clear();
        if (this.idleController != null) {
            this.idleController.dispose();
            this.idleController = null;
        }
        PerfLog.i(TAG, "onDestroy");
        PerfMonitor.stop();
        if (this.handler != null) {
            this.handler.removeCallbacks(this.heartbeatRunnable);
            this.handler = null;
        }
        releaseNetWakeLock();
        WebView wv = this.webView;
        if (wv != null) {
            try {
                wv.setDownloadListener(null);
            } catch (Exception ignored) {
            }
            try {
                wv.removeJavascriptInterface("TavernKeep");
            } catch (Exception ignored) {
            }
            try {
                wv.stopLoading();
            } catch (Exception ignored) {
            }
            try {
                wv.loadUrl("about:blank");
            } catch (Exception ignored) {
            }
            ViewGroup parent = (ViewGroup) wv.getParent();
            if (parent != null) {
                parent.removeView(wv);
            }
            try {
                wv.destroy();
            } catch (Exception ignored) {
            }
            this.webView = null;
        }
        if (this.cacheManager != null) {
            this.cacheManager.shutdown();
            this.cacheManager = null;
        }
        super.onDestroy();
    }
}
