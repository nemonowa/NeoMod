package neo.music;

import com.google.gson.JsonObject;
import net.minecraft.network.chat.Component;

/**
 * ブラウザで開く再生用のページ (HTML 1 枚)。YouTube の IFrame Player API で曲を流し、
 * MusicBridge の /sync に長い問い合わせをして、ゲーム側の指示 (曲・一時停止・音量) に追いつく。
 * ブラウザは、ページの中で一度クリックされるまで音の自動再生を許さないので、最初に「開始」ボタンを押してもらう。
 * ゲームとの接続が続けて切れたら (ゲームを閉じたなど)、曲を一時停止する。
 */
final class MusicPage {
    private MusicPage() {}

    static String html(String token) {
        JsonObject text = new JsonObject();
        for (String key : new String[] {"start", "hint", "waiting", "playing", "paused", "idle", "lost", "keep"}) {
            text.addProperty(key, Component.translatable("neo.music.page." + key).getString());
        }
        return TEMPLATE.replace("%TOKEN%", token).replace("%TEXT%", text.toString())
                .replace("%TITLE%", escape(Component.translatable("neo.music.title").getString()));
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static final String TEMPLATE = """
            <!DOCTYPE html>
            <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>%TITLE%</title>
            <style>
            body{margin:0;background:#1e1e1e;color:#ddd;font:15px/1.5 system-ui,sans-serif;display:flex;flex-direction:column;align-items:center}
            main{width:min(720px,94vw);padding:20px 0}
            h1{font-size:18px;margin:0 0 8px}
            #now{font-size:16px;color:#fff;min-height:1.5em;overflow-wrap:anywhere}
            #state{color:#9a9a9a;margin-bottom:12px}
            #box{position:relative;aspect-ratio:16/9;background:#000;border:1px solid #333}
            #p,#box iframe{position:absolute;inset:0;width:100%;height:100%}
            #start{position:absolute;inset:0;display:flex;flex-direction:column;gap:10px;align-items:center;justify-content:center;background:#000c;z-index:1}
            #start button{font:inherit;font-size:17px;padding:10px 26px;border:2px solid #6c6;background:#2a4a2a;color:#fff;cursor:pointer}
            .note{color:#888;font-size:13px;margin-top:10px}
            </style></head><body><main>
            <h1>%TITLE%</h1>
            <div id="now"></div><div id="state"></div>
            <div id="box"><div id="p"></div><div id="start"><button id="go"></button><span id="hint"></span></div></div>
            <div class="note" id="keep"></div>
            </main>
            <script>
            "use strict";
            const T="%TOKEN%",L=%TEXT%;
            const $=id=>document.getElementById(id);
            $("go").textContent=L.start;$("hint").textContent=L.hint;$("keep").textContent=L.keep;$("state").textContent=L.waiting;
            let player=null,ready=false,g=-1,r=-1,err=0,fails=0,title="";
            const st=()=>player&&ready?player.getPlayerState():-1;
            function show(){
              const s=st();
              $("now").textContent=title?"\\u266A "+title:"";
              $("state").textContent=fails>=3?L.lost:!title?L.idle:s===1?L.playing:s===2?L.paused:L.waiting;
              document.title=title?title+" - "+"%TITLE%":"%TITLE%";
            }
            async function sync(w,ev){
              const res=await fetch("/sync?t="+T+"&g="+g+"&r="+r+"&s="+st()+"&e="+err+"&w="+(w?1:0)+"&ev="+(ev?1:0),{cache:"no-store"});
              if(!res.ok)throw new Error(res.status);
              return res.json();
            }
            function apply(d){
              if(!ready)return;
              if(d.g!==g){
                g=d.g;err=0;title=d.title;
                if(d.id){player.loadVideoById(d.id);}else{player.stopVideo();}
              }
              if(d.r!==r){
                if(d.id){
                  const s=st();
                  if(d.p){if(s===1||s===3)player.pauseVideo();}
                  else if(s===2){player.playVideo();}
                }
                player.setVolume(d.v);
              }
              r=d.r;show();
            }
            function report(){sync(false,true).then(apply).catch(()=>{});}
            async function loop(){
              for(;;){
                try{const d=await sync(true);fails=0;apply(d);}
                catch(e){
                  fails++;
                  if(fails>=3&&ready&&st()===1)player.pauseVideo();
                  show();
                  await new Promise(f=>setTimeout(f,2000));
                }
              }
            }
            window.onYouTubeIframeAPIReady=()=>{$("go").disabled=false;};
            $("go").disabled=true;
            $("go").onclick=()=>{
              $("start").remove();
              player=new YT.Player("p",{width:"100%",height:"100%",
                playerVars:{autoplay:1,playsinline:1,rel:0,origin:location.origin},
                events:{
                  onReady:()=>{ready=true;loop();},
                  onStateChange:()=>{show();report();},
                  onError:e=>{err=e.data||1;report();}
                }});
            };
            </script>
            <script src="https://www.youtube.com/iframe_api"></script>
            </body></html>
            """;
}
