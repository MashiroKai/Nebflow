package nebflow.gateway.ws

import cats.effect.{IO, Ref}
import com.comcast.ip4s.*
import munit.CatsEffectSuite
import nebflow.agent.SharedResources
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

import scala.concurrent.duration.*

/**
 * BU 按需围观入口批 · 支1（2026-12-02）：`/ws/browser-watch` 路由的服务端闸，
 * 走真实 HTTP upgrade＋零依赖 node ws 客户端（内置 http+crypto 手写握手，裸工作
 * 树可用——接管面 BrowserTakeoverWebSocketSpec 同款验法但无 'ws' 模块依赖）。覆盖
 * 设计稿 §十一 支1 测试清单的两条可远端断言：
 *   - A4 服务端半：watch 连接对 input／elements 一律回错误状态（无输入通道）；
 *   - A7 无票腿：无效/过期票回「围观票无效或已过期」（有效票腿需真实浏览器会话，
 *     归真机端到端收尾门槛——支1 只断言机制面）。
 * 票族语义（一次性/过期/归属不匹配/无主拒围观）由 BrowserWatchTicketSpec 单测钉住。
 */
class BrowserWatchGateSpec extends CatsEffectSuite:

  test("watch 连接：无效票被拒；input／elements 一律回错误状态") {
    val root = os.temp.dir(prefix = "watch-real-ws-")
    val previous = PathUtil.dataRoot
    PathUtil.setDataRoot(root)
    OwnerIdentity.resetCache()
    def enc(s: String) = Base64.getUrlEncoder.withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8))
    val token = s"${enc("{}")}.${enc("""{"sub":"fixture-owner"}""")}.signature"
    val store = SessionStore(root / "sessions", root / "tasks")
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
            mcpManager = mcp
          )
          Router("/" -> routes.routes).orNotFound
        }
        .build
      _ <- runner.use { server =>
        IO.blocking {
          // 零依赖 ws 客户端（node 内置 http+crypto 手写升级握手与帧编解码）——
          // 裸工作树没有 npm node_modules（接管面同款验法的 'ws' 依赖在裸树缺席）。
          // 客户端帧必须带掩码（RFC 6455）；服务端帧不掩码，只处理 text/ping/close。
          val script =
            """const http=require('http'),crypto=require('crypto');
              |const p=process.argv[1], cookie=process.argv[2], name=process.argv[3];
              |const key=crypto.randomBytes(16).toString('base64');
              |const req=http.request({host:'127.0.0.1',port:p,path:'/ws/browser-watch',headers:{
              |  'Connection':'Upgrade','Upgrade':'websocket','Sec-WebSocket-Version':'13','Sec-WebSocket-Key':key,
              |  'Origin':`http://127.0.0.1:${p}`,'Cookie':`${name}=${cookie}`}});
              |const t=setTimeout(()=>{console.error('timeout');process.exit(2)},5000);
              |const kinds=['input','elements'];
              |let n=0, sock=null;
              |function masked(op,payload){
              |  const mask=crypto.randomBytes(4); const len=payload.length; let head;
              |  if(len<126){head=Buffer.alloc(2);head[1]=0x80|len;}
              |  else{head=Buffer.alloc(4);head[1]=0x80|126;head.writeUInt16BE(len,2);}
              |  head[0]=0x80|op;
              |  const m=Buffer.alloc(len); for(let i=0;i<len;i++)m[i]=payload[i]^mask[i%4];
              |  return Buffer.concat([head,mask,m]);}
              |function writeText(str){sock.write(masked(0x1,Buffer.from(str,'utf8')));}
              |function parseFrame(buf){
              |  if(buf.length<2)return null; const op=buf[0]&0x0f; let len=buf[1]&0x7f; let off=2;
              |  if(len===126){if(buf.length<4)return null;len=buf.readUInt16BE(2);off=4;}
              |  else if(len===127){if(buf.length<10)return null;len=Number(buf.readBigUInt64BE(2));off=10;}
              |  if(buf.length<off+len)return null;
              |  return {op,payload:buf.slice(off,off+len),consumed:off+len};}
              |req.on('upgrade',(res,socket,head)=>{
              |  sock=socket; let buf=head;
              |  socket.on('data',d=>{buf=Buffer.concat([buf,d]);let f;
              |    while((f=parseFrame(buf))){buf=buf.slice(f.consumed);handle(f);}});
              |  socket.on('error',e=>{console.error(e.message);process.exit(5)});
              |  sendNext();});
              |req.on('response',r=>{console.error('handshake rejected: '+r.statusCode);process.exit(6)});
              |req.on('error',e=>{console.error(e.message);process.exit(5)});
              |req.end();
              |function sendNext(){writeText(n===0?JSON.stringify({type:'start',ticket:'start-bogus'}):JSON.stringify({type:kinds[n-1]}));}
              |function handle(f){
              |  if(f.op===9){sock.write(masked(0xA,f.payload));return;}
              |  if(f.op!==1)return;
              |  const x=JSON.parse(f.payload.toString('utf8'));
              |  if(n===0){if(x.type!=='status'||x.error!=='围观票无效或已过期')process.exit(3);}
              |  else{if(x.type!=='status'||x.error!=='围观连接不接受输入；如需操作请走接管')process.exit(4);}
              |  if(++n<3)sendNext(); else{clearTimeout(t);sock.write(masked(0x8,Buffer.alloc(0)));process.exit(0);}}""".stripMargin
          val p = new ProcessBuilder(
            "node",
            "-e",
            script,
            server.address.getPort.toString,
            auth.sessionId,
            GatewaySessionStore.CookieName
          ).redirectErrorStream(true).start()
          val output = new String(p.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
          assertEquals(p.waitFor(), 0, output)
        }.timeout(15.seconds)
      }
    yield ()).guarantee(IO { PathUtil.setDataRoot(previous); OwnerIdentity.resetCache(); os.remove.all(root) })
  }

end BrowserWatchGateSpec
