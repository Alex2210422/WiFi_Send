package com.alex.wificam;

/** The web page shown in the phone's browser. */
final class Page {

    private Page() {
    }

    static final String HTML = "<!doctype html><html><head><meta charset=utf-8>"
            + "<meta name=viewport content='width=device-width,initial-scale=1,viewport-fit=cover'>"
            + "<meta name=apple-mobile-web-app-capable content=yes>"
            + "<title>WiFi Cam</title><style>"
            + "html,body{margin:0;height:100%;background:#000;color:#eee;font-family:-apple-system,system-ui,sans-serif}"
            + "body{display:flex;flex-direction:column}"
            + "#v{flex:1;position:relative;overflow:hidden}"
            + "#i{position:absolute;left:50%;top:50%;transform:translate(-50%,-50%)}"
            + "#s{font-size:13px;color:#9ca3af;text-align:center;padding:6px}"
            + ".b{display:flex;gap:8px;padding:8px 10px;padding-bottom:max(10px,env(safe-area-inset-bottom))}"
            + "button,a{flex:1;padding:14px 4px;border:0;border-radius:12px;background:#1f2937;color:#fff;"
            + "font-size:16px;text-align:center;text-decoration:none;font-family:inherit}"
            + "button:active,a:active{background:#374151}"
            + ".f{display:flex;gap:6px;padding:0 10px}"
            + ".f button{padding:9px 0;font-size:14px;border-radius:10px}"
            + ".f button.on{background:#2563eb}"
            + "</style></head><body>"
            + "<div id=v><img id=i alt=''></div>"
            + "<div id=s>Connecting...</div>"
            + "<div class=f id=f></div>"
            + "<div class=b><button onclick=sw()>Switch</button><button onclick=ro()>Rotate</button>"
            + "<a href='/snap.jpg' download>Snapshot</a></div>"
            + "<script>"
            + "var i=document.getElementById('i'),v=document.getElementById('v'),s=document.getElementById('s'),r=0,front=false;"
            + "function fit(){var W=v.clientWidth,H=v.clientHeight,w=i.naturalWidth||16,h=i.naturalHeight||9;"
            + "var q=(r%180)!=0;var bw=q?h:w,bh=q?w:h;var k=Math.min(W/bw,H/bh);"
            + "i.style.width=(w*k)+'px';i.style.height=(h*k)+'px';"
            + "i.style.transform='translate(-50%,-50%) rotate('+r+'deg)';}"
            + "var F=[5,10,15,20,25,30],fb=document.getElementById('f');"
            + "F.forEach(function(n){var b=document.createElement('button');b.textContent=n+' fps';"
            + "b.onclick=function(){get('/fps',n)};b.dataset.v=n;fb.appendChild(b);});"
            + "function info(j){r=j.rotation;front=j.front;"
            + "Array.prototype.forEach.call(fb.children,function(b){b.className=(+b.dataset.v==j.fps)?'on':''});"
            + "s.textContent=(j.error?'Error: '+j.error:(front?'Front camera':'Back camera'))+' \\u00b7 viewers: '+j.viewers;fit();}"
            + "function get(u,v){fetch(u+'?t='+Date.now()+(v?'&v='+v:'')).then(function(x){return x.json()}).then(info).catch(function(){});}"
            + "function go(){i.src='/stream?t='+Date.now();}"
            + "function sw(){get('/switch');}"
            + "function ro(){get('/rotate');}"
            + "i.onload=fit;"
            + "i.onerror=function(){s.textContent='Reconnecting...';setTimeout(go,2000);};"
            + "window.addEventListener('resize',fit);"
            + "document.addEventListener('visibilitychange',function(){if(!document.hidden){go();get('/info');}});"
            + "setInterval(function(){fit();get('/info');},3000);"
            + "go();get('/info');"
            + "</script></body></html>";
}
