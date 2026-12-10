package nebflow.gateway

import cats.effect.{IO, Ref}
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.actor.{ActorRef, InteractionHubCommand}
import nebflow.agent.SharedResources
import nebflow.core.project.ProjectStore
import nebflow.llm.ModelCandidate
import nebflow.shared.{NebflowServiceConfig, PathUtil, ServiceLlmConfig}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*

import java.nio.charset.StandardCharsets
import java.nio.file.Files

class BranchMergeRoutesSpec extends CatsEffectSuite:
  private val previous = PathUtil.dataRoot
  private var root: os.Path = os.pwd
  private var currentResources: SharedResources = null

  override def beforeEach(context: BeforeEach): Unit =
    root = os.temp.dir(prefix = "branch-merge-routes-")
    PathUtil.setDataRoot(root / "data")
    currentResources = makeResources

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(previous)
    os.remove.all(root)

  private def makeResources = SharedResources(
    llm = null,
    dispatcher = null,
    sessionStore = null,
    projectRoot = root,
    thinkingConfigRef = null,
    rateLimiter = null,
    fileChangeTracker = null,
    contextWindow = 100000,
    agentLibrary = null,
    taskStore = null,
    historyArchiver = null,
    fileLockManager = null,
    sessionModelOverrides = Ref.unsafe[IO, Map[String, ModelCandidate]](Map.empty),
    providerRegistry = null,
    healthMonitor = null,
    actorSystem = null,
    voiceMutedRef = Ref.unsafe[IO, Boolean](false)
  )

  private def mountedRoutes =
    val r = new RestApiRoutes(
      tokenRef = Ref.unsafe[IO, String]("merge-test"),
      configRef =
        Ref.unsafe[IO, NebflowServiceConfig](NebflowServiceConfig(llm = ServiceLlmConfig(providers = Map.empty))),
      sharedResources = currentResources,
      sessionStore = null,
      wsRoutes = null
    ).routes
    org.http4s.server.Router("/api" -> r)

  private def requestOpt(
    method: Method,
    path: String,
    body: Json = Json.obj(),
    auth: Boolean = true
  ): IO[Option[Response[IO]]] =
    val req = Request[IO](method, Uri.unsafeFromString(path)).withEntity(body)
    val authenticated =
      if auth then req.putHeaders(Header.Raw(org.typelevel.ci.CIString("Authorization"), "Bearer merge-test"))
      else req
    mountedRoutes(authenticated).value

  private def setupRepo(ws: os.Path, policyJson: String, integration: String = "feat/base"): Unit =
    os.makeDir.all(ws)
    os.proc("git", "init", "-b", "main").call(cwd = ws)
    os.proc("git", "config", "user.email", "spec@stand.local").call(cwd = ws)
    os.proc("git", "config", "user.name", "Stand Spec").call(cwd = ws)
    os.write(ws / "README.md", "base\n")
    os.proc("git", "add", "README.md").call(cwd = ws)
    os.proc("git", "commit", "-m", "init").call(cwd = ws)
    if integration != "main" then os.proc("git", "branch", integration).call(cwd = ws)
    os.makeDir.all(ws / ".nebflow")
    os.write.over(ws / ".nebflow" / "branch-policy.json", policyJson)
    os.proc("git", "add", "-f", ".nebflow/branch-policy.json").call(cwd = ws)
    os.proc("git", "commit", "-m", "policy").call(cwd = ws)
    if integration != "main" then os.proc("git", "branch", "-f", integration, "HEAD").call(cwd = ws)

    val wt = ws / ".stand" / "worktrees" / "wt-1"
    os.makeDir.all(wt / os.up)
    os.proc("git", "worktree", "add", "-b", "feat/ui-1", wt.toString, integration).call(cwd = ws)
    os.write(wt / "work.txt", "done\n")
    os.proc("git", "add", "work.txt").call(cwd = wt)
    os.proc("git", "commit", "-m", "work").call(cwd = wt)
    os.makeDir.all(ws / ".stand" / "registry")
    Files.writeString(
      (ws / ".stand" / "registry" / "wt-1.json").toNIO,
      s"""{"wt":"wt-1","branch":"feat/ui-1","task_id":"3975","base_ref":"$integration","state":"active"}""",
      StandardCharsets.UTF_8
    )

  test("branch-merges requires auth and confirmation, and merges on confirmed desktop POST") {
    val ws = root / "workspace"
    val policy =
      """{"version":1,"integrationLine":"feat/base","mergeOnComplete":true,"acceptCheck":"echo ok","protectedTargets":["main","release*"]}"""
    for
      _ <- IO(setupRepo(ws, policy))
      _ <- ProjectStore.create("example", ws.toString, None, "# example\n")
      anon <- requestOpt(Method.GET, "/api/projects/example/branch-merges", auth = false)
      _ = assertEquals(anon.map(_.status), Some(Status.Forbidden))
      listed <- requestOpt(Method.GET, "/api/projects/example/branch-merges")
      listBody <- listed.get.as[Json]
      _ = assertEquals(listed.map(_.status), Some(Status.Ok))
      _ = assertEquals(listBody.hcursor.downField("branches").downArray.get[Int]("ahead"), Right(1))
      unconfirmed <- requestOpt(
        Method.POST,
        "/api/projects/example/branch-merges",
        Json.obj("taskId" -> "3975".asJson, "worktreeId" -> "wt-1".asJson)
      )
      _ = assertEquals(unconfirmed.map(_.status), Some(Status.BadRequest))
      merged <- requestOpt(
        Method.POST,
        "/api/projects/example/branch-merges",
        Json.obj("taskId" -> "3975".asJson, "worktreeId" -> "wt-1".asJson, "confirmed" -> true.asJson)
      )
      mergedBody <- merged.get.as[Json]
    yield
      assertEquals(merged.map(_.status), Some(Status.Ok))
      assertEquals(mergedBody.hcursor.get[String]("status"), Right("merged"))
      assert(mergedBody.hcursor.get[String]("mergeSha").isRight)
  }

  test("mobile or protected branch merge emits confirmation card instead of merging directly") {
    val ws = root / "workspace-mobile"
    val policy =
      """{"version":1,"integrationLine":"main","mergeOnComplete":true,"protectedTargets":["main","release*"]}"""
    for
      captured <- Ref.of[IO, List[InteractionHubCommand]](Nil)
      fakeHub = new ActorRef[InteractionHubCommand]:
        val path: nebflow.actor.ActorPath = nebflow.actor.ActorPath("test", "hub")
        def !(msg: InteractionHubCommand): IO[Unit] = captured.update(_ :+ msg)
        def ?[Reply](
          makeMsg: ActorRef[Reply] => InteractionHubCommand,
          timeout: Option[scala.concurrent.duration.FiniteDuration]
        ): IO[Reply] = IO.raiseError(new UnsupportedOperationException("?"))
      _ <- currentResources.interactionHubRef.set(Some(fakeHub))
      _ <- IO(setupRepo(ws, policy, integration = "main"))
      _ <- ProjectStore.create("example", ws.toString, None, "# example\n")
      resp <- requestOpt(
        Method.POST,
        "/api/projects/example/branch-merges",
        Json.obj(
          "taskId" -> "3975".asJson,
          "worktreeId" -> "wt-1".asJson,
          "confirmed" -> true.asJson,
          "clientType" -> "mobile".asJson,
          "sessionId" -> "main".asJson
        )
      )
      respBody <- resp.get.as[Json]
      cmds <- captured.get
    yield
      assertEquals(resp.map(_.status), Some(Status.Accepted))
      assertEquals(respBody.hcursor.get[String]("status"), Right("approval_requested"))
      assertEquals(cmds.size, 1)
  }

end BranchMergeRoutesSpec
