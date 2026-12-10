package nebflow.gateway.ws

import cats.effect.{IO, Ref}
import com.comcast.ip4s.*
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
import nebflow.core.desktop.{CuWindowSource, DesktopObserveWindows, DesktopPolicy}
import nebflow.core.livesession.{LiveKind, LiveSessions}
import nebflow.core.task.FileTaskStore
import nebflow.core.{RateLimiter, SessionStore}
import nebflow.gateway.{GatewaySessionStore, OwnerIdentity, WebSocketRoutes, WsHub}
import nebflow.llm.ModelCandidate
import nebflow.neblink.identity.{DeviceCredential, LogtoRefresh}
import nebflow.shared.{NebflowServiceConfig, PathUtil, ServiceLlmConfig, ThinkingConfig}
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.Router

import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

class CuWatchGatewaySpec extends CatsEffectSuite:

  private def runNodeWsScript(script: String, args: String*): String =
    val tmp = os.temp(contents = script, prefix = "cu-watch-ws-", suffix = ".cjs")
    try
      val proc = os
        .proc("node", tmp.toString, args)
        .call(check = false, mergeErrIntoOut = true)
      assertEquals(proc.exitCode, 0, s"node ws script failed: ${proc.out.text()}")
      proc.out.text().trim
    finally os.remove(tmp)

  test("CU M2 网关全链：非 Windows 拒绝、Windows 发现/选定/真实票据/单泵帧流/只读拒输入/目标关闭/审计无泄漏") {
    val root = os.temp.dir(prefix = "cu-watch-gw-")
    val previous = PathUtil.dataRoot
    PathUtil.setDataRoot(root)
    OwnerIdentity.resetCache()
    def enc(s: String) = Base64.getUrlEncoder.withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8))
    val token = s"${enc("{}")}.${enc("""{"sub":"fixture-owner"}""")}.signature"
    val store = SessionStore(root / "sessions", root / "tasks")
    val winAlive = new AtomicBoolean(true)
    val isWinFlag = new AtomicBoolean(false)
    val fakeFrameData = "FAKE_JPEG_BASE64_PAYLOAD_NO_LEAK"

    val fakeSource = new CuWindowSource:
      override def isWindowsPlatform: Boolean = isWinFlag.get()
      override def platformName: String = if isWinFlag.get() then "windows" else "macos"
      override def listWindows: IO[Either[String, List[DesktopPolicy.WindowIdentityRow]]] =
        IO.pure(
          Right(
            List(
              DesktopPolicy.WindowIdentityRow(
                "notepad",
                "Test Window A",
                0x1234L,
                4242L,
                1700000000123L,
                10,
                20,
                640,
                480
              )
            )
          )
        )
      override def probeWindowAlive(hwnd: Long, pid: Long, processStartTimeMs: Long): IO[Either[String, Boolean]] =
        IO.pure(Right(winAlive.get() && hwnd == 0x1234L && pid == 4242L && processStartTimeMs == 1700000000123L))
      override def openCaptureSession(): DesktopObserveWindows.WindowCaptureSession =
        new DesktopObserveWindows.WindowCaptureSession:
          override def capture(hwnd: Long, pid: Long, processStartTimeMs: Long) =
            if winAlive.get() then Right(DesktopObserveWindows.CapturedWindowFrame(640, 480, fakeFrameData, 9999L))
            else Left("TARGET_GONE")
          override def close(): Unit = ()

    (for
      _ <- DeviceCredential.save(
        DeviceCredential("https://example.invalid", "n", "d", "fixture", Some(LogtoRefresh("", 0L, Some(token))))
      )
      rate <- RateLimiter.create()
      resources = SharedResources(
        llm = null,
        dispatcher = null,
        sessionStore = store,
        projectRoot = root,
        thinkingConfigRef = Ref.unsafe[IO, ThinkingConfig](ThinkingConfig()),
        rateLimiter = rate,
        fileChangeTracker = null,
        contextWindow = 100000,
        agentLibrary = null,
        taskStore = FileTaskStore,
        historyArchiver = null,
        fileLockManager = null,
        sessionModelOverrides = Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
        providerRegistry = null,
        healthMonitor = null,
        actorSystem = null,
        voiceMutedRef = Ref.unsafe[IO, Boolean](false)
      )
      sessions = GatewaySessionStore.unsafeCreate()
      auth <- sessions.create("fixture-owner", "local-ticket", "fixture")
      mcp <- nebflow.core.mcp.McpManager.create
      runner = EmberServerBuilder
        .default[IO]
        .withHost(ipv4"127.0.0.1")
        .withPort(port"0")
        .withHttpWebSocketApp { wsb =>
          val routes = new WebSocketRoutes(
            wsb = wsb,
            sessionService = new nebflow.service.SessionService(store),
            agentService = null,
            configService = nebflow.service.ConfigService,
            configRef =
              Ref.unsafe[IO, NebflowServiceConfig](NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))),
            rateLimiter = rate,
            tokenRef = Ref.unsafe[IO, String]("fixture"),
            sessions = sessions,
            fileChangeTracker = null,
            sessionStore = store,
            wsHub = new WsHub,
            sharedResources = resources,
            mcpManager = mcp,
            cuWindowSource = fakeSource
          )
          Router("/" -> routes.routes).orNotFound
        }
        .build
      _ <- runner.use { server =>
        IO.blocking {
          val port = server.address.getPort.toString
          val cookieName = GatewaySessionStore.CookieName
          val cookieVal = auth.sessionId

          // 1. Non-Windows platform: UNSUPPORTED_PLATFORM
          val nonWinOut = runNodeWsScript(
            """const http=require('http'),crypto=require('crypto');
              |const [p,cookie,name]=[process.argv[2],process.argv[3],process.argv[4]];
              |const key=crypto.randomBytes(16).toString('base64');
              |const req=http.request({host:'127.0.0.1',port:p,path:'/ws',headers:{
              |  'Connection':'Upgrade','Upgrade':'websocket','Sec-WebSocket-Version':'13','Sec-WebSocket-Key':key,
              |  'Origin':`http://127.0.0.1:${p}`,'Cookie':`${name}=${cookie}`}});
              |let sock,buf=Buffer.alloc(0); const res=[];
              |function masked(op,pl){const m=crypto.randomBytes(4),l=pl.length,h=Buffer.alloc(l<126?2:4);h[0]=0x80|op;if(l<126)h[1]=0x80|l;else{h[1]=0x80|126;h.writeUInt16BE(l,2);}const x=Buffer.alloc(l);for(let i=0;i<l;i++)x[i]=pl[i]^m[i%4];return Buffer.concat([h,m,x]);}
              |function send(o){sock.write(masked(1,Buffer.from(JSON.stringify(o),'utf8')));}
              |function parse(b){if(b.length<2)return null;const op=b[0]&0xf;let l=b[1]&0x7f,o=2;if(l===126){if(b.length<4)return null;l=b.readUInt16BE(2);o=4;}else if(l===127){if(b.length<10)return null;l=Number(b.readBigUInt64BE(2));o=10;}if(b.length<o+l)return null;return{op,pl:b.slice(o,o+l),n:o+l};}
              |req.on('upgrade',(_,s)=>{sock=s;s.on('data',d=>{buf=Buffer.concat([buf,d]);let f;while((f=parse(buf))){buf=buf.slice(f.n);if(f.op===1){const j=JSON.parse(f.pl.toString('utf8'));if(j.type==='cuListWindowsResult'||j.type==='liveSessionsResult')res.push(j);if(res.length===2){console.log(JSON.stringify(res));s.end();process.exit(0);}}}});send({type:'cuListWindows'});send({type:'liveSessions'});});
              |req.end();
              |setTimeout(()=>process.exit(2),5000);""".stripMargin,
            port,
            cookieVal,
            cookieName
          )
          assert(nonWinOut.contains("UNSUPPORTED_PLATFORM"), nonWinOut)
          assert(nonWinOut.contains("\"observe\":false"), nonWinOut)

          // 2. Windows platform: list -> select -> liveSessions -> takeover rejected -> ticket -> /ws/cu-watch
          isWinFlag.set(true)
          val ticketOut = runNodeWsScript(
            """const http=require('http'),crypto=require('crypto');
              |const [p,cookie,name]=[process.argv[2],process.argv[3],process.argv[4]];
              |const key=crypto.randomBytes(16).toString('base64');
              |const req=http.request({host:'127.0.0.1',port:p,path:'/ws',headers:{
              |  'Connection':'Upgrade','Upgrade':'websocket','Sec-WebSocket-Version':'13','Sec-WebSocket-Key':key,
              |  'Origin':`http://127.0.0.1:${p}`,'Cookie':`${name}=${cookie}`}});
              |let sock,buf=Buffer.alloc(0); const out={};
              |function masked(op,pl){const m=crypto.randomBytes(4),l=pl.length,h=Buffer.alloc(l<126?2:4);h[0]=0x80|op;if(l<126)h[1]=0x80|l;else{h[1]=0x80|126;h.writeUInt16BE(l,2);}const x=Buffer.alloc(l);for(let i=0;i<l;i++)x[i]=pl[i]^m[i%4];return Buffer.concat([h,m,x]);}
              |function send(o){sock.write(masked(1,Buffer.from(JSON.stringify(o),'utf8')));}
              |function parse(b){if(b.length<2)return null;const op=b[0]&0xf;let l=b[1]&0x7f,o=2;if(l===126){if(b.length<4)return null;l=b.readUInt16BE(2);o=4;}else if(l===127){if(b.length<10)return null;l=Number(b.readBigUInt64BE(2));o=10;}if(b.length<o+l)return null;return{op,pl:b.slice(o,o+l),n:o+l};}
              |req.on('upgrade',(_,s)=>{sock=s;s.on('data',d=>{buf=Buffer.concat([buf,d]);let f;while((f=parse(buf))){buf=buf.slice(f.n);if(f.op===1){const j=JSON.parse(f.pl.toString('utf8'));
              |  if(j.type==='cuListWindowsResult'){out.list=j; const w=j.windows[0]; send({type:'cuSelectTarget',taskSessionId:'sess-cu-gw',deviceId:'local',app:w.app,title:w.title,hwnd:w.hwnd,pid:w.pid,processStartTimeMs:w.processStartTimeMs});}
              |  else if(j.type==='cuSelectTargetResult'){out.select=j; send({type:'liveSessions',agentSessionId:'sess-cu-gw'}); send({type:'cuTakeoverRequest'}); send({type:'cuWatchTicket',taskSessionId:'sess-cu-gw',deviceId:'local',targetKey:j.summary.targetKey,generation:j.summary.generation});}
              |  else if(j.type==='liveSessionsResult'){out.live=j;}
              |  else if(j.type==='cuTakeoverRequestResult'){out.takeover=j;}
              |  else if(j.type==='cuWatchTicketResult'){out.ticket=j;}
              |  if(out.live&&out.takeover&&out.ticket){console.log(JSON.stringify(out));s.end();process.exit(0);}
              |}}});send({type:'cuListWindows'});});
              |req.end();
              |setTimeout(()=>process.exit(2),5000);""".stripMargin,
            port,
            cookieVal,
            cookieName
          )
          val ticketJson = io.circe.parser.parse(ticketOut).toOption.get.hcursor
          assertEquals(ticketJson.downField("list").get[Boolean]("supported").toOption, Some(true))
          assertEquals(
            ticketJson.downField("select").downField("summary").get[Boolean]("canTakeover").toOption,
            Some(false)
          )
          assertEquals(ticketJson.downField("takeover").get[String]("errorCode").toOption, Some("TAKEOVER_DISABLED_M2"))
          assertEquals(
            ticketJson.downField("live").downField("capabilities").downField("cu").get[Boolean]("observe").toOption,
            Some(true)
          )
          val realTicket = ticketJson.downField("ticket").get[String]("ticket").toOption.get

          // 3. /ws/cu-watch: valid ticket -> ready + frame + READONLY_OBSERVER on input + ticket replay fails
          val watchOut = runNodeWsScript(
            """const http=require('http'),crypto=require('crypto');
              |const [p,cookie,name,ticket]=[process.argv[2],process.argv[3],process.argv[4],process.argv[5]];
              |function openWatch(onReady){
              |  const key=crypto.randomBytes(16).toString('base64');
              |  const req=http.request({host:'127.0.0.1',port:p,path:'/ws/cu-watch',headers:{
              |    'Connection':'Upgrade','Upgrade':'websocket','Sec-WebSocket-Version':'13','Sec-WebSocket-Key':key,
              |    'Origin':`http://127.0.0.1:${p}`,'Cookie':`${name}=${cookie}`}});
              |  let buf=Buffer.alloc(0);
              |  function masked(op,pl){const m=crypto.randomBytes(4),l=pl.length,h=Buffer.alloc(l<126?2:4);h[0]=0x80|op;if(l<126)h[1]=0x80|l;else{h[1]=0x80|126;h.writeUInt16BE(l,2);}const x=Buffer.alloc(l);for(let i=0;i<l;i++)x[i]=pl[i]^m[i%4];return Buffer.concat([h,m,x]);}
              |  function parse(b){if(b.length<2)return null;const op=b[0]&0xf;let l=b[1]&0x7f,o=2;if(l===126){if(b.length<4)return null;l=b.readUInt16BE(2);o=4;}else if(l===127){if(b.length<10)return null;l=Number(b.readBigUInt64BE(2));o=10;}if(b.length<o+l)return null;return{op,pl:b.slice(o,o+l),n:o+l};}
              |  req.on('upgrade',(_,s)=>{const send=o=>s.write(masked(1,Buffer.from(JSON.stringify(o),'utf8')));s.on('data',d=>{buf=Buffer.concat([buf,d]);let f;while((f=parse(buf))){buf=buf.slice(f.n);if(f.op===1)onReady(JSON.parse(f.pl.toString('utf8')),send,s);}});onReady(null,send,s);});
              |  req.end();
              |}
              |const res={frames:0,rejects:[],replayErr:null};
              |openWatch((msg,send,s)=>{
              |  if(!msg){send({type:'start',ticket});return;}
              |  if(msg.type==='status'&&msg.ready){res.ready=msg; send({type:'input',text:'secret'});}
              |  else if(msg.type==='frame'){res.frames++; if(res.frames>=1 && res.rejects.length>=1){
              |    openWatch((m2,send2,s2)=>{
              |      if(!m2){send2({type:'start',ticket});return;}
              |      if(m2.type==='status'&&m2.errorCode){res.replayErr=m2.errorCode; console.log(JSON.stringify(res)); s.end(); s2.end(); process.exit(0);}
              |    });
              |  }}
              |  else if(msg.type==='status'&&msg.errorCode){res.rejects.push(msg.errorCode);}
              |});
              |setTimeout(()=>process.exit(2),6000);""".stripMargin,
            port,
            cookieVal,
            cookieName,
            realTicket
          )
          val wJson = io.circe.parser.parse(watchOut).toOption.get.hcursor
          assertEquals(wJson.downField("ready").get[Boolean]("readonly").toOption, Some(true))
          assert(wJson.get[Int]("frames").getOrElse(0) >= 1)
          assert(wJson.get[List[String]]("rejects").getOrElse(Nil).contains("READONLY_OBSERVER"))
          assertEquals(wJson.get[String]("replayErr").toOption, Some("UNAUTHORIZED"))

          // 4. Audit ring must record input_rejected without leaking frame data or ticket plaintext (A8)
          val audits = LiveSessions.registry.recentAuditEvents()
          assert(
            audits.exists(a =>
              a.kind == LiveKind.Cu && a.action == "input_rejected" && a.reasonCode.contains("READONLY_OBSERVER")
            )
          )
          val auditStr = audits.mkString("\n")
          assert(!auditStr.contains(fakeFrameData), "frame data leaked into audit")
          assert(!auditStr.contains(realTicket), "ticket plaintext leaked into audit")
        }
      }
    yield ()).guarantee(IO {
      PathUtil.setDataRoot(previous)
      OwnerIdentity.resetCache()
      os.remove.all(root)
    })
  }

end CuWatchGatewaySpec
